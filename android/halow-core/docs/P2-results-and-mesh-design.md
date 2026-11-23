# P2 results + design note: minimum 802.11s upper MAC for one HT-HD01

Pins: morse_driver tag `mm8108-2.2.3`; firmware `mm8108b2-rl.bin` (softMAC, 506 120 B, crc32 `0x15d8d055`,
14 PT_LOAD segments), firmware string `rel_mm8108_2_2_3_2026_Oct_13`, command ABI 57.20.0.
Chip flags reported by the softMAC image: `S1G | TX_BEACON_COMPLETION | HW_SCAN | CHIP_HALT_IRQ | BUSY_ON_WAKE |
HW_REATTACH | FULLMAC_REPORT`.

Scope (from the user, this session): the goal is **one mesh peer on the HT-HD01 fleet**. P3 (FullMAC STA) is
skipped. Monitor mode is finished minimally. Next is the softMAC upper MAC for 802.11s with a single HD01:
beacons, peering (SAE/AMPE), data frames, then HWMP, then batman-adv interop.

---------------------------------------------------------------------------------------------------------------

## 1. P2 result — monitor mode on hardware (Samsung SM-G991U1, dongle 325b:8100, MM8108B2)

Sequence (all through the YAPS command channel, ids from `morse_commands.h`):

| step | driver reference | result on silicon |
|------|------------------|-------------------|
| boot `mm8108b2-rl.bin` | `morse_firmware_init` path, same as P1 | `BOOT OK in 1 try, ready after ~400 ms`, HEALTH_CHECK ok |
| `ADD_INTERFACE` type `MORSE_CMD_INTERFACE_TYPE_MON` (3) | `morse_cmd_add_if` (command.c:909) | vif id **0** |
| `SET_CHANNEL` 925 000 000 Hz, op 2 MHz, pri 2 MHz, pri-1 MHz idx 0 | `morse_cmd_set_channel` (command.c:749) | ok; firmware applied **24.0 dBm** |
| listen 30 s | `morse_mac_skb_recv` → monitor branch (mac.c:7070) | **87 frames, 0 errors**, RSSI −19…−14 dBm |

* 29 S1G beacons + 58 QoS data frames, **all from one transmitter, `ec:b5:0a:ff:8c:22`** (the HD01).
* Beacon spacing measured 1021–1027 ms over 8 gaps ⇒ 1000 TU, matching the beacon-interval field below.
* Every frame arrived on `RX_Q` (queue 4) as channel DATA; **no firmware events** were raised.
* RX frames include the 4-byte FCS (RX status flag `FCS_INCLUDED`). The upper MAC must strip it.
  (The capture summariser's IE walker currently reads those 4 bytes as a bogus trailing IE; cosmetic, SSID/Mesh-ID
  are unaffected.)
* Capture file (not in the repo): `scratchpad/captures/hd01-ch46.pcap`, radiotap + 802.11 (linktype 127).

### What the HD01 actually advertises (decoded from the first beacon)

S1G beacon = extension frame, subtype 1, `FC = 0x401c`: Security bit set, no Next-TBTT, no compressed-SSID, no ANO.

| element | bytes | meaning |
|---------|-------|---------|
| S1G Beacon Compatibility (213) | `5000 e803 00000000` | compat 0x0050, **beacon interval 0x03e8 = 1000 TU**, TSF completion 0 |
| TIM (5) | `0001` | 2 bytes |
| S1G Capabilities (217, 15 B) | `9e00 40f8 800c 0002 0000 fd00 fa01 00` | copy verbatim to start; derive properly later |
| S1G Operation (232, 6 B) | `03 02 2d 2e c4cc` | width byte 0x03, op-class byte 0x02, **primary ch 45, operating ch 46**, basic MCS/NSS 0xccc4. Channel 46 = 902 + 0.5×46 = **925.0 MHz**, primary 1 MHz = 45 (924.5 MHz) = our `pri1MhzIdx 0` |
| SSID (0) | zero-length | wildcard, as for any mesh beacon |
| RSN (48, 20 B) | `0100 000fac04 0100 000fac04 0100 000fac08 c000` | v1, group **CCMP**, pairwise **CCMP**, AKM **SAE** (00-0f-ac:8), RSN caps **0x00c0 = MFPR + MFPC (PMF required)** |
| Mesh ID (114) | `openmanet` | |
| Mesh Configuration (113, 7 B) | `01 01 00 01 01 01 11` | path-sel 1 (HWMP), metric 1 (airtime), congestion 0, sync 1 (neighbour offset), **auth 1 (SAE)**, formation 0x01 (**connected to mesh gate**, 0 peerings), capability **0x11** = accepting peers + **MBCA enabled**, **forwarding bit (3) clear ⇒ mesh_fwding = 0** |
| (no RSNXE, ID 244) | – | suggests SAE **hunting-and-pecking**, not H2E (inference; confirm in the first SAE commit) |

Group data frames (sample of 3): QoS data, ToDS=0 FromDS=1, **Protected**, DA broadcast, TA = SA = the node,
QoS-control `0x0120` (ack policy no-ack, **mesh-control-present** bit set), then a CCMP header with
**key id 1** and a packet number that increments by exactly 1 per frame (`0x1cf8 → 0x1cf9 → 0x1cfa`). So the HD01
sends CCMP group traffic (MGTK, key index 1) at ~1.9 frames/s. They are encrypted, so what they carry is unknown; rate and
size (80 B) fit periodic mesh broadcasts, but that is not confirmed.

---------------------------------------------------------------------------------------------------------------

## 2. What the Morse driver gives us, and what it does not

**Morse driver provides (we port it):** the host↔firmware contract for a softMAC mesh vif — interface/channel/BSS/mesh
commands, beacon generation hand-off, STA state, key install, TX info + rate code, RX status, and the S1G on-air
frame formats (`dot11ah/`).

**The Morse driver does NOT provide** SAE, AMPE, the peer-link FSM, HWMP, mesh path tables or MBCA logic — on Linux
those are `mac80211` (mesh_plink.c, mesh_hwmp.c, …) plus `wpa_supplicant`. There is no Morse function to cite for them;
the references are IEEE 802.11-2020 (§12.4 SAE, §14.5 AMPE, §14.2–14.3 mesh peering/HWMP) and the wpa_supplicant /
mac80211 source. This is the bulk of the new code.

### 2.1 Firmware-facing contract (cited)

| need | driver reference (tag mm8108-2.2.3) |
|------|--------------------------------------|
| start-up for a softMAC host | `morse_mac_ops_start` (mac.c:2854): GET_VERSION → **`morse_cmd_set_crypto_in_host(mors, crypto_in_host)`** (mac.c:2893, command.c:2916; param `MORSE_CMD_PARAM_ID_CRYPTO_IN_HOST = 30`, morse_commands.h:3379) → dynamic-PS timeout → AMPDU feedback |
| mesh interface | `morse_cmd_add_if` (command.c:909) with `MORSE_CMD_INTERFACE_TYPE_MESH = 5` (morse_commands.h:463; already `IfType.MESH`) |
| channel / power | `morse_cmd_set_channel` (command.c:749), `morse_cmd_set_txpower` (command.c:810) — already used for monitor |
| beacon params | `morse_cmd_cfg_bss` (command.c:998) → `BSS_CONFIG {beacon_interval_tu, dtim_period, cssid}` (morse_commands.h:511) |
| mesh start | `morse_cmd_set_mesh_config` (mesh.c:163) → `morse_cmd_cfg_mesh_bss` (mesh.c:137) → `morse_cmd_cfg_mesh` (command.c): `MESH_CONFIG {opcode START/STOP, enable_beaconing, mbca_config, min_beacon_gap_ms, tbtt_adj_timer_interval_ms, mbss_start_scan_duration_ms}` (struct at morse_commands.h:1575). Mesh-ID/max-plinks are host state, **not** sent to the firmware |
| beacons | two paths exist. (a) host-generated: firmware raises beacon IRQ bit `17 + vif` (hw.h:97-98) → `morse_beacon_irq_handle` (beacon.c:538) → `morse_beacon_tasklet` (beacon.c:440) → `morse_beacon_generate` (beacon.c:343) → TX on the beacon queue with `morse_beacon_fill_tx_info` (beacon.c:140: **MCS0, NSS1, S1G_SHORT preamble, S1G_1M for 1 MHz, 1 attempt, IMMEDIATE_REPORT**). (b) firmware-offloaded: `BEACON_OFFLOAD` command with TLVs (`morse_hw_beacon_can_offload` hw_beacon.c:461, `morse_hw_beacon_offload_insert_tlvs` hw_beacon.c:499, struct morse_commands.h:2092). Offloaded IEs are limited to S1G-compat, TIM, S1G-cap, S1G-op, short-beacon-interval, SSID, vendor (hw_beacon.c:19-27) — **the mesh ID / mesh config / RSN IEs are not in that list**, so see open question O2 |
| S1G beacon format | `morse_beacon_convert_ies_and_populate_skb` (beacon.c:167), `morse_beacon_insert_ies` (beacon.c:262); RX side `rx_s1g_to_11n.c` (mesh beacons carry Mesh ID plus a zero-length SSID; the Linux layer turns them into 11n beacons — we parse the S1G form directly and skip that layer) |
| peers | `morse_mac_ops_sta_state` (mac.c:5101) → `morse_cmd_sta_state` (`SET_STA_STATE {sta_addr, aid, state, uapsd_queues, flags}`, morse_commands.h:713); AIDs tracked in `ap->aid_bitmap` for AP *and* MESH_POINT (mac.c:5271) |
| keys | `morse_mac_ops_set_key` (mac.c:5539) → `morse_cmd_install_key` (command.c:1062: `INSTALL_KEY {pn, aid, key_idx, cipher, key_length, key_type PTK/GTK, key[]}`, morse_commands.h:1146); **CCMP/GCMP only — `WLAN_CIPHER_SUITE_AES_CMAC` is explicitly `-EOPNOTSUPP`** (mac.c:5539+) so BIP/IGTK is always host-side |
| TX | `morse_mac_ops_tx` (mac.c:2343) and `morse_mac_tx_mgmt_frame` (mac.c:6410: mgmt frames go to the **MGMT queue** with `MORSE_SKB_CHAN_MGMT`, default `tx_bw_mhz = 1`); `morse_mac_fill_tx_info` (mac.c:1039): VIF id in flags bits 4-11, `HW_ENCRYPT` + key idx only if a hw key is set, mgmt TID = highest, rates from `morse_rc_sta_fill_tx_rates` (we use one fixed rate); rate-code layout in `morse_rate_code.h` (preamble b0-3, MCS b4-7, NSS b8-9, BW b10-12) |
| RX | `morse_mac_skb_recv` (mac.c:7070) → `morse_mac_process_s1g_mgmt`; mesh hook `morse_mac_process_mesh_rx_mgmt` (mesh.c:743, only dynamic-peering bookkeeping); firmware delivers broadcast mgmt (beacons) with a NULL vif |
| TSF | the driver itself does **not** implement mesh TSF sync: `morse_mac_ops_get_tsf` returns 0 and `morse_mac_ops_offset_tsf` is `#ifdef NOT_YET` (mac.c) — so neighbour-offset sync is not required for interop with a Linux/Morse peer |

### 2.2 Crypto strategy

The driver has a host-crypto mode (`is_sw_crypto_mode() || is_thin_lmac_mode()` → `CRYPTO_IN_HOST=1`, mac.c:2893).
**Plan: set `CRYPTO_IN_HOST = 1` and do all CCMP / BIP in the host.** That removes every dependency on firmware key-slot
semantics (aid, hw_key_idx, PN hand-off) from the first milestones; `INSTALL_KEY` offload can come later as an
optimisation. Needed host crypto: AES-128 (JCE), AES-CCM (CCMP), AES-CMAC (BIP + SAE/KDF helper), AES-SIV (AMPE),
HMAC-SHA256 / KDF (SAE, PMKID, MTK), P-256 point math (SAE group 19) — all built on `AES/ECB` and `BigInteger`; no
BouncyCastle dependency, no hidden APIs.

---------------------------------------------------------------------------------------------------------------

## 3. Milestones (each ends with a stop-and-report)

Everything is unit-tested against a fake chip plus **known-answer vectors** (RFC 4493 CMAC, RFC 5297 SIV, 802.11
Annex J CCMP/SAE vectors) before it touches the radio.

* **M1 — our mesh beacon is on the air and the HD01 reacts.**
  `ADD_INTERFACE(MESH)` → `SET_CHANNEL` → `BSS_CONFIG{1000 TU, dtim 1}` → `MESH_CONFIG{START, beaconing on, mbca 0}` →
  beacons built from the decoded HD01 IE set (Mesh ID `openmanet`, same S1G-op/cap, RSN/SAE, Mesh Config with accepting-peers).
  *Exit:* the HD01 sends us a peering/auth frame addressed to our MAC (visible in our own RX), proving it sees our beacon.
  Beacon path (host IRQ vs offload) decided here — open question O2.
* **M2 — SAE + AMPE peering with the one HD01.**
  SAE commit/confirm (group 19, passphrase from the encrypted store; never logged), PMK/PMKID, AMPE Open/Confirm with
  AES-SIV-protected MIC/GTKdata/IGTKdata, plink FSM (LISTEN→OPEN_SENT→CNF_RCVD→ESTAB, holding/timeouts per 802.11 §14.5),
  MTK/MGTK/IGTK derivation, `SET_STA_STATE` (assoc, our AID allocation).
  *Exit:* we decrypt the HD01's group frames (CCMP header key id 1) and the node shows us as an established peer.
* **M3 — mesh data frames.**
  Mesh Control field (flags, TTL, seq; no extension since forwarding is off), QoS-data framing, CCMP TX/RX, S1G rate selection
  (fixed rate first), TX-status handling. *Exit:* the HD01's periodic broadcasts decode to a recognisable payload
  (expected: batman-adv, ethertype 0x4305) and a frame of ours is accepted by it.
* **M4 — HWMP, minimal.** With `mesh_fwding = 0` (verified from the beacon capability byte) the HD01 should reach
  direct peers without path discovery. Implement only what is observed on air: answer PREQ for our own address with PREP,
  ignore the rest. Skipped if M3 shows no HWMP traffic.
* **M5 — batman-adv interop (BATMAN_V).** ELP + OGMv2, TT, unicast/broadcast encapsulation, so the phone is a real node
  on `10.41.0.0/16`. Packet formats come from batman-adv `packet.h` **at the version running on the HD01** (compat
  version, TVLVs) — not covered by the Morse driver. Separate design note before coding. Then feed frames into OpenRoute's
  gVisor stack through the existing `MeshRouter` LongWave link (the dongle must never own its own VpnService).

---------------------------------------------------------------------------------------------------------------

## 4. Open questions (resolved on hardware or from the node, not guessed)

* **O1** `struct morse_cmd_req_mesh_config` byte layout (morse_commands.h:1575) — read before M1 coding; only the
  fill order in `morse_cmd_cfg_mesh` has been read so far.
* **O2** Beacon path. The offload IE list lacks Mesh ID / Mesh Config / RSN, so the offload path probably cannot carry a
  mesh beacon; the host-IRQ path (`morse_beacon_tasklet`) then applies, and its timing jitter on Android userspace matters
  (does the chip stamp the timestamp and keep TBTT, or does the host?). Read `morse_beacon_generate` /
  `morse_hw_beacon_can_offload` fully and check `GET_CAPABILITIES` before M1.
* **O3** Do mesh peers need `SET_STA_STATE` + an AID for the firmware to transmit to them / rate-select, and does a
  mesh peer get an AID from mac80211 at all? (`morse_mac_ops_sta_state` reads `sta->aid`.) We allocate our own 1…N and test.
* **O4** Behaviour of RX with `CRYPTO_IN_HOST = 1` (flag `DECRYPTED` absent, full CCMP header delivered) — expected, to be confirmed in M2.
* **O5** SAE variant and anything else node-side: the beacon has no RSNXE (⇒ hunting-and-pecking?), PMF is required, MBCA is
  advertised. **Cheapest resolution is the node's own config** — the HD01's `/etc/config/wireless` with the key redacted
  (`uci show wireless | sed -E 's/(key|sae_password)=.*/\1=<redacted>/'`) and `batctl -v`; that settles `sae_pwe`, `mesh_fwding`,
  MBCA settings and the batman-adv version in one go. Not required to start M1.
* **O6** MBCA: the HD01 advertises it. We start with `mbca_config = 0` (the driver's own `morse_mesh_init` default is
  `TBTT_SEL_ENABLE`, mesh.c:867); a one-peer mesh should not need beacon collision avoidance.

## 5. Risks, stated plainly

* The Morse reference covers the radio side only. SAE, AMPE and the plink FSM are written from the standard and the
  wpa_supplicant/mac80211 sources and must interoperate with a real mac80211 + wpa_supplicant node on the first try per
  frame — expect several on-air iterations per milestone, each with a pcap of both our TX attempt results and the HD01's reaction.
* Host-generated beacons from Android userspace may be too jittery for the HD01's peer-timeout logic (O2); if so the
  fallback is offload plus an explanation of what it cannot carry, which would need a decision from you.
* batman-adv interop (M5) is its own large piece; the mesh-gate bit in the HD01 beacon means the node believes it is
  connected to a gateway, which is good for routing but is untested here.
* Licensing is unchanged: this module is GPL-2.0-or-later; combined distribution with Tailscale code is still an open decision.
