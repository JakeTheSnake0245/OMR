/*
 * wpa_supplicant driver backend for the HaLow USB dongle driven by halow-core (OpenMANET_Route).
 *
 * wpa_supplicant owns SAE, AMPE and the 802.11s peer-link state machine. This backend is the thin
 * "mac80211 side": every driver operation is forwarded over a local socket to halow-core, which owns
 * the radio (beaconing, station table, key install, mgmt/data frame TX/RX).
 *
 * Wire protocol (all integers little-endian), one frame =
 *     u32 length   bytes that follow this field (>= 4)
 *     u16 type
 *     u16 id       request id (0 = no response expected); a RESP echoes the id
 *     payload
 * Requests (this driver -> halow-core): HALOW_REQ_*. halow-core answers each request that has a
 * non-zero id with HALOW_RESP: `i32 result` followed by an operation-specific payload.
 * Events (halow-core -> this driver): HALOW_EVT_*.
 * halow-core's protocol codec (halow-core/.../mesh/BridgeProtocol.kt) is the other half; keep the two
 * in step.
 *
 * Driver parameter (driver_param=... in wpa_supplicant.conf): `sock=<address>` where <address> is
 * `@name` (abstract unix socket, what the app uses), `/path` (unix socket) or `host:port` (TCP, for
 * development against a mock).
 *
 * This software may be distributed under the terms of the BSD license.
 * See README for more details.
 */

#include "includes.h"
#include <sys/socket.h>
#include <sys/un.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <errno.h>
#include <poll.h>

#include "common.h"
#include "driver.h"
#include "eloop.h"
#include "common/ieee802_11_defs.h"
#include "common/wpa_common.h"
#include "common/morse/morse_commands.h" /* enum morse_cmd_param_id / _action, for param_get_set */

#define HALOW_PROTO_VERSION 1
#define HALOW_MAX_FRAME (64 * 1024)

enum halow_msg {
	HALOW_REQ_HELLO = 0x0001,
	HALOW_REQ_SET_S1G_CHANNEL = 0x0010,
	HALOW_REQ_SET_S1G_OP_CLASS = 0x0011,
	HALOW_REQ_SET_BSS_COLOR = 0x0012,
	HALOW_REQ_JOIN_MESH = 0x0020,
	HALOW_REQ_LEAVE_MESH = 0x0021,
	HALOW_REQ_SET_MESH_CONFIG = 0x0022,
	HALOW_REQ_MBCA_CONF = 0x0023,
	HALOW_REQ_SET_MESH_DYNAMIC_PEERING = 0x0024,
	HALOW_REQ_SEND_MLME = 0x0030,
	HALOW_REQ_STA_ADD = 0x0040,
	HALOW_REQ_STA_REMOVE = 0x0041,
	HALOW_REQ_STA_SET_FLAGS = 0x0042,
	HALOW_REQ_SET_KEY = 0x0050,
	HALOW_REQ_GET_SEQNUM = 0x0051,
	HALOW_REQ_CHANNEL_INFO = 0x0060,
	HALOW_REQ_PARAM_GET_SET = 0x0070,
	HALOW_RESP = 0x7fff,
	HALOW_EVT_RX_MGMT = 0x0100,
	HALOW_EVT_NEW_PEER = 0x0101,
	HALOW_EVT_TX_STATUS = 0x0102,
};

struct halow_pending_evt {
	struct halow_pending_evt *next;
	u16 type;
	size_t len;
	u8 data[];
};

struct halow_driver_data {
	void *ctx;
	char ifname[IFNAMSIZ + 1];
	u8 addr[ETH_ALEN];
	int fd;
	u16 next_id;
	u8 *rxbuf;
	size_t rxlen;
	struct halow_pending_evt *evq_head, *evq_tail;
	int evq_scheduled;
	u32 freq_khz;
	int chwidth_mhz;
	u8 prim_chwidth_mhz;
	u8 prim_idx;
};

/* --- little-endian helpers ------------------------------------------------------------------- */

static void put_le16(u8 **p, u16 v) { WPA_PUT_LE16(*p, v); *p += 2; }
static void put_le32(u8 **p, u32 v) { WPA_PUT_LE32(*p, v); *p += 4; }
static void put_u8(u8 **p, u8 v) { *(*p)++ = v; }
static void put_bytes(u8 **p, const void *d, size_t n)
{
	if (n)
		os_memcpy(*p, d, n);
	*p += n;
}

/* --- transport -------------------------------------------------------------------------------- */

static int halow_connect(const char *addr)
{
	int fd;

	if (addr[0] == '@' || addr[0] == '/') {
		struct sockaddr_un sun;
		socklen_t slen;

		os_memset(&sun, 0, sizeof(sun));
		sun.sun_family = AF_UNIX;
		fd = socket(AF_UNIX, SOCK_STREAM, 0);
		if (fd < 0)
			return -1;
		if (addr[0] == '@') {
			size_t n = os_strlen(addr + 1);

			if (n + 1 > sizeof(sun.sun_path)) {
				close(fd);
				return -1;
			}
			sun.sun_path[0] = '\0';
			os_memcpy(sun.sun_path + 1, addr + 1, n);
			slen = offsetof(struct sockaddr_un, sun_path) + 1 + n;
		} else {
			os_strlcpy(sun.sun_path, addr, sizeof(sun.sun_path));
			slen = sizeof(sun);
		}
		if (connect(fd, (struct sockaddr *)&sun, slen) < 0) {
			close(fd);
			return -1;
		}
		return fd;
	} else {
		struct sockaddr_in sin;
		char host[64];
		const char *colon = os_strrchr(addr, ':');
		int one = 1;

		if (!colon || (size_t)(colon - addr) >= sizeof(host))
			return -1;
		os_memcpy(host, addr, colon - addr);
		host[colon - addr] = '\0';
		os_memset(&sin, 0, sizeof(sin));
		sin.sin_family = AF_INET;
		sin.sin_port = htons(atoi(colon + 1));
		if (inet_pton(AF_INET, host, &sin.sin_addr) != 1)
			return -1;
		fd = socket(AF_INET, SOCK_STREAM, 0);
		if (fd < 0)
			return -1;
		setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
		if (connect(fd, (struct sockaddr *)&sin, sizeof(sin)) < 0) {
			close(fd);
			return -1;
		}
		return fd;
	}
}

static int halow_write_all(int fd, const u8 *buf, size_t len)
{
	while (len) {
		ssize_t n = send(fd, buf, len, MSG_NOSIGNAL);

		if (n < 0) {
			if (errno == EINTR)
				continue;
			return -1;
		}
		buf += n;
		len -= n;
	}
	return 0;
}

static int halow_send(struct halow_driver_data *drv, u16 type, u16 id,
		      const u8 *payload, size_t plen)
{
	u8 hdr[8];
	u8 *p = hdr;

	if (drv->fd < 0)
		return -1;
	put_le32(&p, 4 + plen);
	put_le16(&p, type);
	put_le16(&p, id);
	if (halow_write_all(drv->fd, hdr, sizeof(hdr)) < 0 ||
	    (plen && halow_write_all(drv->fd, payload, plen) < 0)) {
		wpa_printf(MSG_ERROR, "halow: bridge write failed: %s", strerror(errno));
		return -1;
	}
	return 0;
}

/* Read exactly one frame (blocking up to timeout_ms). Returns payload length or -1. */
static int halow_read_frame(struct halow_driver_data *drv, int timeout_ms,
			    u16 *type, u16 *id, u8 **payload)
{
	struct pollfd pfd = { .fd = drv->fd, .events = POLLIN };
	u8 hdr[8];
	size_t got = 0, plen;
	u8 *buf;

	while (got < sizeof(hdr)) {
		ssize_t n;

		if (poll(&pfd, 1, timeout_ms) <= 0)
			return -1;
		n = recv(drv->fd, hdr + got, sizeof(hdr) - got, 0);
		if (n <= 0)
			return -1;
		got += n;
	}
	{
		u32 len = WPA_GET_LE32(hdr);

		if (len < 4 || len > HALOW_MAX_FRAME)
			return -1;
		plen = len - 4;
	}
	*type = WPA_GET_LE16(hdr + 4);
	*id = WPA_GET_LE16(hdr + 6);
	buf = os_malloc(plen ? plen : 1);
	if (!buf)
		return -1;
	got = 0;
	while (got < plen) {
		ssize_t n;

		if (poll(&pfd, 1, timeout_ms) <= 0) {
			os_free(buf);
			return -1;
		}
		n = recv(drv->fd, buf + got, plen - got, 0);
		if (n <= 0) {
			os_free(buf);
			return -1;
		}
		got += n;
	}
	*payload = buf;
	return (int)plen;
}

static void halow_dispatch_event(struct halow_driver_data *drv, u16 type, const u8 *d, size_t len);

static void halow_deliver_pending(void *eloop_ctx, void *timeout_ctx)
{
	struct halow_driver_data *drv = eloop_ctx;

	drv->evq_scheduled = 0;
	while (drv->evq_head) {
		struct halow_pending_evt *e = drv->evq_head;

		drv->evq_head = e->next;
		if (!drv->evq_head)
			drv->evq_tail = NULL;
		halow_dispatch_event(drv, e->type, e->data, e->len);
		os_free(e);
	}
}

static void halow_queue_event(struct halow_driver_data *drv, u16 type, const u8 *d, size_t len)
{
	struct halow_pending_evt *e = os_malloc(sizeof(*e) + len);

	if (!e)
		return;
	e->next = NULL;
	e->type = type;
	e->len = len;
	os_memcpy(e->data, d, len);
	if (drv->evq_tail)
		drv->evq_tail->next = e;
	else
		drv->evq_head = e;
	drv->evq_tail = e;
	if (!drv->evq_scheduled) {
		drv->evq_scheduled = 1;
		eloop_register_timeout(0, 0, halow_deliver_pending, drv, NULL);
	}
}

/*
 * Synchronous request. Events that arrive while waiting are queued and delivered from the event
 * loop afterwards, never re-entrantly from inside a driver call. Returns the i32 result from the
 * response (or -1 on transport failure); response payload (after the result) is copied to out.
 */
static int halow_rpc(struct halow_driver_data *drv, u16 type, const u8 *payload, size_t plen,
		     u8 *out, size_t *outlen)
{
	u16 id = ++drv->next_id ? drv->next_id : (drv->next_id = 1);
	int deadline_ms = 5000;

	if (halow_send(drv, type, id, payload, plen) < 0)
		return -1;
	for (;;) {
		u16 rtype, rid;
		u8 *rp = NULL;
		int rl = halow_read_frame(drv, deadline_ms, &rtype, &rid, &rp);

		if (rl < 0) {
			wpa_printf(MSG_ERROR, "halow: no response to request 0x%04x", type);
			return -1;
		}
		if (rtype == HALOW_RESP && rid == id) {
			int res = rl >= 4 ? (int)WPA_GET_LE32(rp) : -1;

			if (out && outlen) {
				size_t n = rl > 4 ? (size_t)rl - 4 : 0;

				if (n > *outlen)
					n = *outlen;
				os_memcpy(out, rp + 4, n);
				*outlen = n;
			}
			os_free(rp);
			return res;
		}
		if (rtype >= HALOW_EVT_RX_MGMT)
			halow_queue_event(drv, rtype, rp, rl);
		os_free(rp);
	}
}

static void halow_dispatch_event(struct halow_driver_data *drv, u16 type, const u8 *d, size_t len)
{
	union wpa_event_data ev;

	os_memset(&ev, 0, sizeof(ev));
	switch (type) {
	case HALOW_EVT_RX_MGMT: {
		/* u32 freq_khz | i32 ssi_signal | u16 len | frame */
		u16 flen;

		if (len < 10)
			return;
		flen = WPA_GET_LE16(d + 8);
		if (len < 10u + flen)
			return;
		ev.rx_mgmt.freq = WPA_GET_LE32(d) / 1000;
		ev.rx_mgmt.ssi_signal = (int)WPA_GET_LE32(d + 4);
		ev.rx_mgmt.frame = d + 10;
		ev.rx_mgmt.frame_len = flen;
		wpa_supplicant_event(drv->ctx, EVENT_RX_MGMT, &ev);
		break;
	}
	case HALOW_EVT_NEW_PEER: {
		/* addr[6] | i32 rssi | u16 ie_len | ies */
		u16 ielen;

		if (len < 12)
			return;
		ielen = WPA_GET_LE16(d + 10);
		if (len < 12u + ielen)
			return;
		ev.mesh_peer.peer = d;
		ev.mesh_peer.ies = d + 12;
		ev.mesh_peer.ie_len = ielen;
		wpa_supplicant_event(drv->ctx, EVENT_NEW_PEER_CANDIDATE, &ev);
		break;
	}
	case HALOW_EVT_TX_STATUS: {
		/* addr[6] | u8 ack | u16 len | frame */
		u16 flen;

		if (len < 9)
			return;
		flen = WPA_GET_LE16(d + 7);
		if (len < 9u + flen || flen < 24)
			return;
		ev.tx_status.type = WLAN_FC_TYPE_MGMT;
		ev.tx_status.stype = (WPA_GET_LE16(d + 9) & 0x00f0) >> 4;
		ev.tx_status.dst = d;
		ev.tx_status.data = d + 9;
		ev.tx_status.data_len = flen;
		ev.tx_status.ack = d[6];
		wpa_supplicant_event(drv->ctx, EVENT_TX_STATUS, &ev);
		break;
	}
	default:
		wpa_printf(MSG_DEBUG, "halow: unknown event 0x%04x", type);
	}
}

/* Registered with the event loop: drain whatever the bridge has sent us. */
static void halow_sock_read(int sock, void *eloop_ctx, void *sock_ctx)
{
	struct halow_driver_data *drv = eloop_ctx;
	u16 type, id;
	u8 *payload = NULL;
	int len;

	len = halow_read_frame(drv, 1000, &type, &id, &payload);
	if (len < 0) {
		wpa_printf(MSG_ERROR, "halow: bridge connection lost");
		eloop_unregister_read_sock(drv->fd);
		close(drv->fd);
		drv->fd = -1;
		eloop_terminate();
		return;
	}
	if (type >= HALOW_EVT_RX_MGMT)
		halow_dispatch_event(drv, type, payload, len);
	os_free(payload);
}

/* --- driver ops -------------------------------------------------------------------------------- */

static void *halow_driver_init(void *ctx, const char *ifname)
{
	struct halow_driver_data *drv;

	drv = os_zalloc(sizeof(*drv));
	if (!drv)
		return NULL;
	drv->ctx = ctx;
	drv->fd = -1;
	os_strlcpy(drv->ifname, ifname, sizeof(drv->ifname));
	wpa_printf(MSG_INFO, "halow: driver init for %s", ifname);
	return drv;
}

static void halow_driver_deinit(void *priv)
{
	struct halow_driver_data *drv = priv;

	if (drv->fd >= 0) {
		eloop_unregister_read_sock(drv->fd);
		close(drv->fd);
	}
	eloop_cancel_timeout(halow_deliver_pending, drv, NULL);
	while (drv->evq_head) {
		struct halow_pending_evt *e = drv->evq_head;

		drv->evq_head = e->next;
		os_free(e);
	}
	os_free(drv);
}

/* driver_param="sock=<address>": connect to halow-core and learn the chip's MAC address. */
static int halow_driver_set_param(void *priv, const char *param)
{
	struct halow_driver_data *drv = priv;
	const char *s = param ? os_strstr(param, "sock=") : NULL;
	char addr[108];
	size_t n = 0;
	u8 req[64], *p = req;
	u8 resp[16];
	size_t rlen = sizeof(resp);
	int res;

	if (!s) {
		wpa_printf(MSG_ERROR, "halow: driver_param needs sock=<address>");
		return -1;
	}
	s += 5;
	while (s[n] && s[n] != ' ' && n < sizeof(addr) - 1) {
		addr[n] = s[n];
		n++;
	}
	addr[n] = '\0';
	drv->fd = halow_connect(addr);
	if (drv->fd < 0) {
		wpa_printf(MSG_ERROR, "halow: cannot connect to bridge '%s': %s", addr, strerror(errno));
		return -1;
	}
	put_le16(&p, HALOW_PROTO_VERSION);
	put_bytes(&p, drv->ifname, os_strlen(drv->ifname));
	res = halow_rpc(drv, HALOW_REQ_HELLO, req, p - req, resp, &rlen);
	if (res < 0 || rlen < ETH_ALEN) {
		wpa_printf(MSG_ERROR, "halow: bridge handshake failed (%d)", res);
		close(drv->fd);
		drv->fd = -1;
		return -1;
	}
	os_memcpy(drv->addr, resp, ETH_ALEN);
	wpa_printf(MSG_INFO, "halow: bridge connected, chip MAC " MACSTR, MAC2STR(drv->addr));
	eloop_register_read_sock(drv->fd, halow_sock_read, drv, NULL);
	return 0;
}

static const u8 *halow_driver_get_mac_addr(void *priv)
{
	struct halow_driver_data *drv = priv;

	return drv->addr;
}

/*
 * Hardware modes. Morse's hostap fork configures an S1G mesh through fake 5 GHz "mapped" HT channels
 * (CONFIG_MORSE_5GHZ_MAPPED) and the Linux nl80211 backend reports a matching 5 GHz mode. hostapd derives the
 * Supported Rates element of every mesh peering frame from the mode's rate set, and AMPE authenticates the first
 * element of that frame (the id and length of Supported Rates, 01 08), so without a mode the first element would be
 * something else and the peer could not verify our peering frames. The channel list covers the whole mapped range;
 * halow-core validates the real S1G channel.
 */
#define HALOW_MAP_CHAN_FIRST 36
#define HALOW_MAP_CHAN_LAST 177

static struct hostapd_hw_modes *halow_driver_get_hw_feature_data(void *priv, u16 *num_modes,
								 u16 *flags, u8 *dfs_domain)
{
	/* OFDM rates in units of 100 kbit/s */
	static const int rates[] = { 60, 90, 120, 180, 240, 360, 480, 540 };
	struct hostapd_hw_modes *m;
	int chan, n = 0;

	m = os_zalloc(sizeof(*m));
	if (!m)
		return NULL;
	m->mode = HOSTAPD_MODE_IEEE80211A;
	m->num_channels = HALOW_MAP_CHAN_LAST - HALOW_MAP_CHAN_FIRST + 1;
	m->channels = os_calloc(m->num_channels, sizeof(*m->channels));
	m->rates = os_memdup(rates, sizeof(rates));
	if (!m->channels || !m->rates) {
		os_free(m->channels);
		os_free(m->rates);
		os_free(m);
		return NULL;
	}
	for (chan = HALOW_MAP_CHAN_FIRST; chan <= HALOW_MAP_CHAN_LAST; chan++) {
		struct hostapd_channel_data *c = &m->channels[n++];

		c->chan = chan;
		c->freq = 5000 + 5 * chan;
		c->flag = 0;
		c->allowed_bw = ~0U;
		c->max_tx_power = 30;
		dl_list_init(&c->survey_list);
	}
	m->num_rates = ARRAY_SIZE(rates);
	m->ht_capab = HT_CAP_INFO_SUPP_CHANNEL_WIDTH_SET | HT_CAP_INFO_SHORT_GI20MHZ |
		HT_CAP_INFO_SHORT_GI40MHZ;
	m->mcs_set[0] = 0xff; /* MCS 0-7, one stream */
	m->a_mpdu_params = 0x17;
	*num_modes = 1;
	*flags = 0;
	*dfs_domain = 0;
	return m;
}

static int halow_driver_get_capa(void *priv, struct wpa_driver_capa *capa)
{
	os_memset(capa, 0, sizeof(*capa));
	capa->flags = WPA_DRIVER_FLAGS_MESH | WPA_DRIVER_FLAGS_SAE;
	capa->key_mgmt = WPA_DRIVER_CAPA_KEY_MGMT_SAE;
	capa->enc = WPA_DRIVER_CAPA_ENC_CCMP;
	capa->auth = WPA_DRIVER_AUTH_OPEN;
	capa->max_scan_ssids = 1;
	return 0;
}

static int halow_driver_set_s1g_channel(void *priv, int oper_freq, int oper_chwidth,
					u8 prim_chwidth, u8 prim_1mhz_ch_idx)
{
	struct halow_driver_data *drv = priv;
	u8 req[16], *p = req;

	wpa_printf(MSG_INFO, "halow: set_s1g_channel %d kHz bw=%d prim_bw=%u prim_idx=%u",
		   oper_freq, oper_chwidth, prim_chwidth, prim_1mhz_ch_idx);
	drv->freq_khz = oper_freq;
	drv->chwidth_mhz = oper_chwidth;
	drv->prim_chwidth_mhz = prim_chwidth;
	drv->prim_idx = prim_1mhz_ch_idx;
	put_le32(&p, oper_freq);
	put_le32(&p, oper_chwidth);
	put_u8(&p, prim_chwidth);
	put_u8(&p, prim_1mhz_ch_idx);
	return halow_rpc(drv, HALOW_REQ_SET_S1G_CHANNEL, req, p - req, NULL, NULL);
}

static int halow_driver_set_s1g_op_class(void *priv, u8 opclass, u8 prim_opclass)
{
	struct halow_driver_data *drv = priv;
	u8 req[4], *p = req;

	wpa_printf(MSG_INFO, "halow: set_s1g_op_class %u primary %u", opclass, prim_opclass);
	put_u8(&p, opclass);
	put_u8(&p, prim_opclass);
	return halow_rpc(drv, HALOW_REQ_SET_S1G_OP_CLASS, req, p - req, NULL, NULL);
}

static int halow_driver_set_bss_color(void *priv, u8 color)
{
	struct halow_driver_data *drv = priv;

	wpa_printf(MSG_INFO, "halow: set_bss_color %u", color);
	return halow_rpc(drv, HALOW_REQ_SET_BSS_COLOR, &color, 1, NULL, NULL);
}

static int halow_driver_init_mesh(void *priv)
{
	wpa_printf(MSG_DEBUG, "halow: init_mesh");
	return 0;
}

/*
 * The rest of the Morse extension block of struct wpa_driver_ops (driver.h, CONFIG_DRIVER_NL80211_MORSE). None of
 * these is part of mesh operation; each has an explicit behaviour so a missing feature is visible in the log instead
 * of being a NULL op that hostap reports as "Driver interface not defined".
 *
 *   - features this driver does not provide report failure (-1) and say so
 *   - disabling a feature that is off anyway is a successful no-op (hostapd calls raw_global_enable(false) and
 *     cac_conf(false) unconditionally while setting up an interface)
 */
static int halow_driver_set_ecsa_parameters(void *priv, u8 global_oper_class, u8 prim_chwidth,
					    int oper_chwidth, int oper_freq, u8 prim_1mhz_ch_idx,
					    u8 prim_global_op_class, u32 s1g_capab)
{
	wpa_printf(MSG_INFO, "halow: set_ecsa_parameters: channel switch announcements are not supported");
	return -1;
}

static int halow_driver_set_mbssid_info(void *priv, const char *tx_iface, u8 max_bss_index)
{
	wpa_printf(MSG_INFO, "halow: set_mbssid_info: multiple BSSID is not supported");
	return -1;
}

static int halow_driver_set_keep_alive(void *priv, u16 bss_max_idle_period, bool as_11ah)
{
	wpa_printf(MSG_INFO, "halow: set_keep_alive: keep-alive offload is a station feature");
	return -1;
}

static int halow_driver_twt_conf(void *priv, struct morse_twt *twt_config)
{
	wpa_printf(MSG_INFO, "halow: twt_conf: target wake time is not supported on a mesh point");
	return -1;
}

static int halow_driver_cac_conf(void *priv, bool enable)
{
	if (!enable)
		return 0;
	wpa_printf(MSG_INFO, "halow: cac_conf: centralized authentication control is not supported");
	return -1;
}

static int halow_driver_raw_global_enable(void *priv, bool enable)
{
	if (!enable)
		return 0;
	wpa_printf(MSG_INFO, "halow: raw_global_enable: restricted access windows are not supported");
	return -1;
}

static int halow_driver_raw_priority_enable(void *priv, bool enable, u8 prio, u32 start_time_us,
					    u32 duration_us, u8 num_slots, bool cross_slot,
					    u16 max_bcn_spread, u16 nom_stas_per_bcn, u8 praw_period,
					    u8 praw_start_offset)
{
	if (!enable)
		return 0;
	wpa_printf(MSG_INFO, "halow: raw_priority_enable: restricted access windows are not supported");
	return -1;
}

/* Generic firmware parameters: forwarded, halow-core decides (it supports none that a mesh point needs). */
static int halow_driver_param_get_set(void *priv, enum morse_cmd_param_id param_id,
				      enum morse_cmd_param_action action, u32 value_in, u32 *value_out)
{
	struct halow_driver_data *drv = priv;
	u8 req[12], *p = req;
	u8 resp[8];
	size_t rlen = sizeof(resp);
	int res;

	put_le32(&p, param_id);
	put_le32(&p, action);
	put_le32(&p, value_in);
	res = halow_rpc(drv, HALOW_REQ_PARAM_GET_SET, req, p - req, resp, &rlen);
	if (res == 0 && value_out && rlen >= 4)
		*value_out = WPA_GET_LE32(resp);
	return res;
}

/* Morse mesh extensions: mirror morse_cmd_set_mesh_config / process_mbca_conf / dynamic_peering. */
static int halow_driver_set_mesh_config(void *priv, u8 *mesh_id, u8 mesh_id_len,
					u8 beaconless_mode, u8 max_plinks)
{
	struct halow_driver_data *drv = priv;
	u8 req[64], *p = req;

	wpa_printf(MSG_INFO, "halow: set_mesh_config id_len=%u beaconless=%u max_plinks=%u",
		   mesh_id_len, beaconless_mode, max_plinks);
	put_u8(&p, mesh_id_len);
	put_bytes(&p, mesh_id, mesh_id_len > 32 ? 32 : mesh_id_len);
	put_u8(&p, beaconless_mode);
	put_u8(&p, max_plinks);
	return halow_rpc(drv, HALOW_REQ_SET_MESH_CONFIG, req, p - req, NULL, NULL);
}

static int halow_driver_mbca_conf(void *priv, u8 mbca_config, u8 min_beacon_gap,
				  u8 tbtt_adj_interval, u8 beacon_timing_report_interval,
				  u16 mbss_start_scan_duration)
{
	struct halow_driver_data *drv = priv;
	u8 req[16], *p = req;

	wpa_printf(MSG_INFO, "halow: mbca_conf cfg=%u gap=%u tbtt_adj=%u report=%u scan=%u",
		   mbca_config, min_beacon_gap, tbtt_adj_interval, beacon_timing_report_interval,
		   mbss_start_scan_duration);
	put_u8(&p, mbca_config);
	put_u8(&p, min_beacon_gap);
	put_u8(&p, tbtt_adj_interval);
	put_u8(&p, beacon_timing_report_interval);
	put_le16(&p, mbss_start_scan_duration);
	return halow_rpc(drv, HALOW_REQ_MBCA_CONF, req, p - req, NULL, NULL);
}

static int halow_driver_set_mesh_dynamic_peering(void *priv, bool enabled, u8 rssi_margin,
						 u32 blacklist_timeout)
{
	struct halow_driver_data *drv = priv;
	u8 req[8], *p = req;

	wpa_printf(MSG_INFO, "halow: dynamic_peering enabled=%d margin=%u timeout=%u", enabled,
		   rssi_margin, blacklist_timeout);
	put_u8(&p, enabled ? 1 : 0);
	put_u8(&p, rssi_margin);
	put_le32(&p, blacklist_timeout);
	return halow_rpc(drv, HALOW_REQ_SET_MESH_DYNAMIC_PEERING, req, p - req, NULL, NULL);
}

static int halow_driver_join_mesh(void *priv, struct wpa_driver_mesh_join_params *params)
{
	struct halow_driver_data *drv = priv;
	size_t cap = 160 + params->meshid_len + params->ie_len + 64;
	u8 *req = os_malloc(cap), *p = req;
	int i, nrates = 0, res;

	if (!req)
		return -1;
	if (params->basic_rates)
		for (nrates = 0; params->basic_rates[nrates] >= 0 && nrates < 32; nrates++)
			;
	wpa_printf(MSG_INFO,
		   "halow: join_mesh meshid_len=%d ies=%d freq=%d beacon_int=%d dtim=%d flags=0x%x rates=%d",
		   params->meshid_len, params->ie_len, params->freq.freq, params->beacon_int,
		   params->dtim_period, params->flags, nrates);
	wpa_hexdump(MSG_DEBUG, "halow: join_mesh ies", params->ies, params->ie_len);
	put_le32(&p, params->flags);
	put_le16(&p, params->beacon_int);
	put_le16(&p, params->dtim_period);
	put_le32(&p, params->conf.flags);
	put_le32(&p, params->conf.auto_plinks);
	put_le32(&p, params->conf.peer_link_timeout);
	put_le32(&p, params->conf.max_peer_links);
	put_le32(&p, params->conf.rssi_threshold);
	put_le32(&p, params->conf.forwarding);
	put_le32(&p, params->conf.nolearn);
	put_le16(&p, params->conf.ht_opmode);
	put_le32(&p, params->conf.dot11MeshHWMPRootMode);
	put_le32(&p, params->conf.dot11MeshGateAnnouncements);
	put_u8(&p, params->meshid_len);
	put_bytes(&p, params->meshid, params->meshid_len);
	put_le16(&p, params->ie_len);
	put_bytes(&p, params->ies, params->ie_len);
	put_u8(&p, nrates);
	for (i = 0; i < nrates; i++)
		put_le16(&p, params->basic_rates[i]);
	res = halow_rpc(drv, HALOW_REQ_JOIN_MESH, req, p - req, NULL, NULL);
	os_free(req);
	return res;
}

static int halow_driver_leave_mesh(void *priv)
{
	struct halow_driver_data *drv = priv;

	wpa_printf(MSG_INFO, "halow: leave_mesh");
	return halow_rpc(drv, HALOW_REQ_LEAVE_MESH, NULL, 0, NULL, NULL);
}

static int halow_driver_send_mlme(void *priv, const u8 *data, size_t data_len, int noack,
				  unsigned int freq, unsigned int freq_offset,
				  const u16 *csa_offs, size_t csa_offs_len, int no_encrypt,
				  unsigned int wait, int link_id)
{
	struct halow_driver_data *drv = priv;
	u8 *req = os_malloc(16 + data_len), *p = req;
	int res;

	if (!req)
		return -1;
	wpa_printf(MSG_DEBUG, "halow: send_mlme len=%zu noack=%d freq=%u", data_len, noack, freq);
	put_le32(&p, freq);
	put_u8(&p, noack ? 1 : 0);
	put_le32(&p, wait);
	put_le16(&p, data_len);
	put_bytes(&p, data, data_len);
	res = halow_rpc(drv, HALOW_REQ_SEND_MLME, req, p - req, NULL, NULL);
	os_free(req);
	return res;
}

/* Management action frame from the mesh peering code: build the header and send as a mgmt frame. */
static int halow_driver_send_action(void *priv, unsigned int freq, unsigned int freq_offset,
				    unsigned int wait, const u8 *dst, const u8 *src,
				    const u8 *bssid, const u8 *data, size_t data_len, int no_cck,
				    int link_id)
{
	struct halow_driver_data *drv = priv;
	size_t flen = 24 + data_len;
	u8 *f = os_zalloc(flen);
	int res;

	if (!f)
		return -1;
	WPA_PUT_LE16(f, (WLAN_FC_TYPE_MGMT << 2) | (WLAN_FC_STYPE_ACTION << 4));
	os_memcpy(f + 4, dst, ETH_ALEN);
	os_memcpy(f + 10, src, ETH_ALEN);
	os_memcpy(f + 16, bssid, ETH_ALEN);
	os_memcpy(f + 24, data, data_len);
	res = halow_driver_send_mlme(drv, f, flen, 0, freq, freq_offset, NULL, 0, 0, wait, link_id);
	os_free(f);
	return res;
}

static int halow_driver_sta_add(void *priv, struct hostapd_sta_add_params *params)
{
	struct halow_driver_data *drv = priv;
	u8 req[96], *p = req;
	size_t rl = params->supp_rates_len > 32 ? 32 : params->supp_rates_len;

	wpa_printf(MSG_INFO, "halow: sta_add " MACSTR " aid=%u flags=0x%x mask=0x%x plink=%d set=%d",
		   MAC2STR(params->addr), params->aid, params->flags, params->flags_mask,
		   (int)params->plink_state, params->set);
	put_bytes(&p, params->addr, ETH_ALEN);
	put_le16(&p, params->aid);
	put_le16(&p, params->capability);
	put_le16(&p, params->listen_interval);
	put_le32(&p, params->flags);
	put_le32(&p, params->flags_mask);
	put_u8(&p, params->plink_state);
	put_le16(&p, params->peer_aid);
	put_u8(&p, params->set);
	put_u8(&p, rl);
	put_bytes(&p, params->supp_rates, rl);
	return halow_rpc(drv, HALOW_REQ_STA_ADD, req, p - req, NULL, NULL);
}

static int halow_driver_sta_remove(void *priv, const u8 *addr)
{
	struct halow_driver_data *drv = priv;

	wpa_printf(MSG_INFO, "halow: sta_remove " MACSTR, MAC2STR(addr));
	return halow_rpc(drv, HALOW_REQ_STA_REMOVE, addr, ETH_ALEN, NULL, NULL);
}

static int halow_driver_sta_set_flags(void *priv, const u8 *addr, unsigned int total_flags,
				      unsigned int flags_or, unsigned int flags_and)
{
	struct halow_driver_data *drv = priv;
	u8 req[24], *p = req;

	wpa_printf(MSG_INFO, "halow: sta_set_flags " MACSTR " total=0x%x or=0x%x and=0x%x",
		   MAC2STR(addr), total_flags, flags_or, flags_and);
	put_bytes(&p, addr, ETH_ALEN);
	put_le32(&p, total_flags);
	put_le32(&p, flags_or);
	put_le32(&p, flags_and);
	return halow_rpc(drv, HALOW_REQ_STA_SET_FLAGS, req, p - req, NULL, NULL);
}

static int halow_driver_set_key(void *priv, struct wpa_driver_set_key_params *params)
{
	struct halow_driver_data *drv = priv;
	u8 req[96], *p = req;
	size_t seql = params->seq_len > 16 ? 16 : params->seq_len;
	size_t keyl = params->key_len > 48 ? 48 : params->key_len;

	/* Never log key material; indexes and sizes are enough to follow the exchange. */
	wpa_printf(MSG_INFO, "halow: set_key alg=%d idx=%d set_tx=%d addr=%s key_len=%zu pairwise=%d",
		   params->alg, params->key_idx, params->set_tx,
		   params->addr ? "peer" : "none", params->key_len, params->key_flag);
	put_u8(&p, params->alg);
	put_u8(&p, params->addr ? 1 : 0);
	if (params->addr)
		put_bytes(&p, params->addr, ETH_ALEN);
	else
		put_bytes(&p, "\0\0\0\0\0\0", ETH_ALEN);
	put_le32(&p, params->key_idx);
	put_le32(&p, params->set_tx);
	put_le32(&p, params->key_flag);
	put_u8(&p, seql);
	put_bytes(&p, params->seq, seql);
	put_u8(&p, keyl);
	put_bytes(&p, params->key, keyl);
	return halow_rpc(drv, HALOW_REQ_SET_KEY, req, p - req, NULL, NULL);
}

static int halow_driver_get_seqnum(const char *ifname, void *priv, const u8 *addr, int idx,
				   int link_id, u8 *seq)
{
	struct halow_driver_data *drv = priv;
	u8 req[16], *p = req;
	u8 resp[16];
	size_t rlen = sizeof(resp);
	int res;

	put_u8(&p, addr ? 1 : 0);
	if (addr)
		put_bytes(&p, addr, ETH_ALEN);
	else
		put_bytes(&p, "\0\0\0\0\0\0", ETH_ALEN);
	put_le32(&p, idx);
	res = halow_rpc(drv, HALOW_REQ_GET_SEQNUM, req, p - req, resp, &rlen);
	if (res < 0 || rlen < 6)
		return -1;
	os_memcpy(seq, resp, 6);
	return 0;
}

static int halow_driver_set_operstate(void *priv, int state)
{
	return 0;
}

static int halow_driver_channel_info(void *priv, struct wpa_channel_info *ci)
{
	struct halow_driver_data *drv = priv;

	os_memset(ci, 0, sizeof(*ci));
	ci->frequency = drv->freq_khz / 1000;
	switch (drv->chwidth_mhz) {
	case 1:
	case 2:
		ci->chanwidth = CHAN_WIDTH_20;
		break;
	case 4:
		ci->chanwidth = CHAN_WIDTH_40;
		break;
	case 8:
		ci->chanwidth = CHAN_WIDTH_80;
		break;
	default:
		ci->chanwidth = CHAN_WIDTH_20_NOHT;
	}
	ci->center_frq1 = ci->frequency;
	return 0;
}

const struct wpa_driver_ops wpa_driver_halow_ops = {
	.name = "halow",
	.desc = "HaLow dongle via halow-core",
	.init = halow_driver_init,
	.deinit = halow_driver_deinit,
	.set_param = halow_driver_set_param,
	.get_mac_addr = halow_driver_get_mac_addr,
	.get_capa = halow_driver_get_capa,
	.get_hw_feature_data = halow_driver_get_hw_feature_data,
	.set_s1g_channel = halow_driver_set_s1g_channel,
	.set_s1g_op_class = halow_driver_set_s1g_op_class,
	.set_bss_color = halow_driver_set_bss_color,
	.set_ecsa_parameters = halow_driver_set_ecsa_parameters,
	.set_mbssid_info = halow_driver_set_mbssid_info,
	.set_keep_alive = halow_driver_set_keep_alive,
	.twt_conf = halow_driver_twt_conf,
	.cac_conf = halow_driver_cac_conf,
	.raw_global_enable = halow_driver_raw_global_enable,
	.raw_priority_enable = halow_driver_raw_priority_enable,
	.param_get_set = halow_driver_param_get_set,
	.set_mesh_config = halow_driver_set_mesh_config,
	.mbca_conf = halow_driver_mbca_conf,
	.set_mesh_dynamic_peering = halow_driver_set_mesh_dynamic_peering,
	.init_mesh = halow_driver_init_mesh,
	.join_mesh = halow_driver_join_mesh,
	.leave_mesh = halow_driver_leave_mesh,
	.send_mlme = halow_driver_send_mlme,
	.send_action = halow_driver_send_action,
	.sta_add = halow_driver_sta_add,
	.sta_remove = halow_driver_sta_remove,
	.sta_set_flags = halow_driver_sta_set_flags,
	.set_key = halow_driver_set_key,
	.get_seqnum = halow_driver_get_seqnum,
	.set_operstate = halow_driver_set_operstate,
	.channel_info = halow_driver_channel_info,
};
