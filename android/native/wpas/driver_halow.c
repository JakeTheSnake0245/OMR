/*
 * wpa_supplicant driver backend for the HaLow USB dongle driven by halow-core (OpenMANET_Route).
 *
 * wpa_supplicant owns SAE, AMPE and the 802.11s peer-link state machine. This backend is the thin
 * "mac80211 side": every driver operation is forwarded over a local socket to halow-core, which owns
 * the radio (beaconing, station table, key install, mgmt/data frame TX/RX).
 *
 * This software may be distributed under the terms of the BSD license.
 * See README for more details.
 */

#include "includes.h"

#include "common.h"
#include "driver.h"

struct halow_driver_data {
	void *ctx;
	char ifname[IFNAMSIZ + 1];
	u8 addr[ETH_ALEN];
};

static void *halow_driver_init(void *ctx, const char *ifname)
{
	struct halow_driver_data *drv;

	drv = os_zalloc(sizeof(*drv));
	if (!drv)
		return NULL;
	drv->ctx = ctx;
	os_strlcpy(drv->ifname, ifname, sizeof(drv->ifname));
	/* Locally administered placeholder until the bridge reports the chip's MAC. */
	drv->addr[0] = 0x02;
	drv->addr[5] = 0x01;
	wpa_printf(MSG_INFO, "halow: driver init for %s", ifname);
	return drv;
}

static void halow_driver_deinit(void *priv)
{
	os_free(priv);
}

static const u8 *halow_driver_get_mac_addr(void *priv)
{
	struct halow_driver_data *drv = priv;

	return drv->addr;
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

const struct wpa_driver_ops wpa_driver_halow_ops = {
	.name = "halow",
	.desc = "HaLow dongle via halow-core",
	.init = halow_driver_init,
	.deinit = halow_driver_deinit,
	.get_mac_addr = halow_driver_get_mac_addr,
	.get_capa = halow_driver_get_capa,
};
