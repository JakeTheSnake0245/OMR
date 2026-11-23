// SPDX-License-Identifier: GPL-2.0-or-later
//
// Commands a softMAC mesh point needs, ported from morse_driver tag mm8108-2.2.3:
//   morse_cmd_cfg_bss        (command.c:998)   BSS_CONFIG      {u16 beacon_interval_tu, u16 dtim, pad[2], u32 cssid}
//   morse_cmd_cfg_mesh       (command.c)       MESH_CONFIG     {u8 opcode, u8 beaconing, u8 mbca, u8 min_gap,
//                                                               u16 scan_ms, u16 tbtt_adj_ms}   (morse_commands.h:1575)
//   morse_cmd_set_crypto_in_host (command.c:2916)  GET_SET_GENERIC_PARAM {u32 id, u32 action, u32 flags, u32 value}
//   morse_cmd_sta_state      (command.c:1016)  SET_STA_STATE   {addr[6], u16 aid, u16 state, u8 uapsd, u32 flags}
package com.openmanet.halow.core.hostif

import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.putLe32

object CmdIds {
    const val SET_TXPOWER = 0x0003
    const val SET_QOS_PARAMS = 0x0011
    const val SET_STA_STATE = 0x0014
    const val MESH_CONFIG = 0x0039
    const val BSS_BEACON_CONFIG = 0x003D
    const val BSSID_SET = 0x0052
    const val GET_SET_GENERIC_PARAM = 0x003E
}

/** MORSE_CMD_PARAM_ID_* used by the softMAC start-up (morse_commands.h:3350). */
object GenericParam {
    const val DYNAMIC_PS_TIMEOUT_MS = 18
    const val SLOW_CLOCK_MODE = 20
    const val CRYPTO_IN_HOST = 30
    const val ACTION_SET = 0 // MORSE_CMD_PARAM_ACTION_SET

    /** MORSE_CMD_SLOW_CLOCK_MODE_AUTO / _INTERNAL */
    const val SLOW_CLOCK_AUTO = 0

    /** MORSE_DEFAULT_DYNAMIC_PS_TIMEOUT_MS (mac.c:159) */
    const val DEFAULT_DYNAMIC_PS_TIMEOUT_MS = 100
}

/** mac80211 station states as the firmware expects them (enum ieee80211_sta_state). */
object StaState {
    const val NOTEXIST = 0
    const val NONE = 1
    const val AUTH = 2
    const val ASSOC = 3
    const val AUTHORIZED = 4
}

/** One EDCA access category as the firmware wants it (struct morse_cmd_req_set_qos_params). */
class Edca(val aci: Int, val aifs: Int, val cwMin: Int, val cwMax: Int)

object QosDefaults {
    /** S1G_WMM_DEFAULT_TXOP_USECS (dot11ah/s1g_ieee80211.h:24): IEEE 802.11-2020 Table 9-155. */
    const val S1G_TXOP_USEC = 15008

    /**
     * mac80211's default WMM parameters for OFDM (ieee80211_set_wmm_default, cw_min 15) in the firmware's access
     * category numbering (morse_page_aci: BE 0, BK 1, VI 2, VO 3). mac80211 hands these to the driver's conf_tx for
     * every interface it brings up; for a mesh point Morse then replaces the TXOP with the S1G value.
     */
    val MESH: List<Edca> = listOf(
        Edca(aci = 0, aifs = 3, cwMin = 15, cwMax = 1023), // best effort
        Edca(aci = 1, aifs = 7, cwMin = 15, cwMax = 1023), // background
        Edca(aci = 2, aifs = 2, cwMin = 7, cwMax = 15), // video
        Edca(aci = 3, aifs = 2, cwMin = 3, cwMax = 7), // voice
    )
}

/** SET_QOS_PARAMS (morse_cmd_cfg_qos, command.c): contention parameters for one access category. */
fun CommandChannel.setQosParams(vifId: Int, e: Edca, txopUs: Int = QosDefaults.S1G_TXOP_USEC, uapsd: Boolean = false) {
    val body = ByteArray(11)
    body[0] = if (uapsd) 1 else 0
    body[1] = e.aci.toByte()
    body[2] = e.aifs.toByte()
    body[3] = e.cwMin.toByte(); body[4] = (e.cwMin shr 8).toByte()
    body[5] = e.cwMax.toByte(); body[6] = (e.cwMax shr 8).toByte()
    putLe32(body, 7, txopUs)
    call(CmdIds.SET_QOS_PARAMS, body, vifId = vifId).requireOk("SET_QOS_PARAMS")
}

/** BSS_CONFIG: beacon interval in TU, DTIM period and the compressed SSID (0 for mesh). */
fun CommandChannel.configBss(vifId: Int, beaconIntervalTu: Int, dtimPeriod: Int, cssid: Int = 0) {
    val body = ByteArray(8)
    body[0] = beaconIntervalTu.toByte(); body[1] = (beaconIntervalTu shr 8).toByte()
    body[2] = dtimPeriod.toByte(); body[3] = (dtimPeriod shr 8).toByte()
    putLe32(body, 4, cssid)
    call(Cmd.BSS_CONFIG, body, vifId = vifId).requireOk("BSS_CONFIG")
}

/** SET_TXPOWER (morse_cmd_set_txpower, command.c:810): power in quarter-dBm; returns what the firmware applied, in dBm. */
fun CommandChannel.setTxPower(dbm: Int): Double {
    val body = ByteArray(4)
    putLe32(body, 0, dbm * 4)
    val r = call(CmdIds.SET_TXPOWER, body).requireOk("SET_TXPOWER")
    return if (r.body.size >= 4) com.openmanet.halow.core.usb.MorseUsbCommand.getLe32(r.body, 0) / 4.0 else dbm.toDouble()
}

/** BSSID_SET (morse_cmd_set_bssid): a mesh point's BSSID is its own address. */
fun CommandChannel.setBssid(vifId: Int, bssid: ByteArray) {
    require(bssid.size == 6)
    call(CmdIds.BSSID_SET, bssid.copyOf(), vifId = vifId).requireOk("BSSID_SET")
}

/**
 * BSS_BEACON_CONFIG (morse_cmd_config_beacon_timer, command.c:860): switch the firmware's beacon timer on or off.
 * Linux sends this when beaconing is enabled, before the mesh itself is started.
 */
fun CommandChannel.configBeaconTimer(vifId: Int, enabled: Boolean) {
    call(CmdIds.BSS_BEACON_CONFIG, byteArrayOf(if (enabled) 1 else 0), vifId = vifId).requireOk("BSS_BEACON_CONFIG")
}

/** MESH_CONFIG start/stop. With START the firmware begins raising the per-vif beacon interrupt. */
fun CommandChannel.meshConfig(
    vifId: Int,
    start: Boolean,
    beaconing: Boolean,
    mbcaConfig: Int = 0,
    minBeaconGapMs: Int = 0,
    mbssStartScanDurationMs: Int = 0,
    tbttAdjIntervalMs: Int = 0,
) {
    val body = ByteArray(8)
    body[0] = if (start) 0 else 1 // MORSE_CMD_MESH_CONFIG_OPCODE_START = 0 / STOP = 1
    body[1] = if (beaconing) 1 else 0
    body[2] = mbcaConfig.toByte()
    body[3] = minBeaconGapMs.toByte()
    body[4] = mbssStartScanDurationMs.toByte(); body[5] = (mbssStartScanDurationMs shr 8).toByte()
    body[6] = tbttAdjIntervalMs.toByte(); body[7] = (tbttAdjIntervalMs shr 8).toByte()
    call(CmdIds.MESH_CONFIG, body, vifId = vifId).requireOk("MESH_CONFIG")
}

/** GET_SET_GENERIC_PARAM, action SET (morse_cmd_set_crypto_in_host and its siblings in command.c). */
fun CommandChannel.setGenericParam(paramId: Int, value: Int, what: String) {
    val body = ByteArray(16)
    putLe32(body, 0, paramId)
    putLe32(body, 4, GenericParam.ACTION_SET)
    putLe32(body, 8, 0) // flags
    putLe32(body, 12, value)
    call(CmdIds.GET_SET_GENERIC_PARAM, body).requireOk("SET $what")
}

/** morse_cmd_set_crypto_in_host: have the host (us) do CCMP/BIP instead of the firmware. */
fun CommandChannel.setCryptoInHost(enabled: Boolean) =
    setGenericParam(GenericParam.CRYPTO_IN_HOST, if (enabled) 1 else 0, "crypto_in_host")

/**
 * The hardware-wide part of morse_mac_ops_start (mac.c:2854): slow-clock source (module default AUTO), who does
 * crypto, and the dynamic power-save timeout — "a property of the HW, not an interface". The softMAC firmware is
 * not told its power-save timeout otherwise, and asserts when asked to start beaconing.
 */
fun CommandChannel.softMacStart(cryptoInHost: Boolean) {
    setGenericParam(GenericParam.SLOW_CLOCK_MODE, GenericParam.SLOW_CLOCK_AUTO, "slow_clock_mode")
    setCryptoInHost(cryptoInHost)
    setGenericParam(GenericParam.DYNAMIC_PS_TIMEOUT_MS, GenericParam.DEFAULT_DYNAMIC_PS_TIMEOUT_MS, "dynamic_ps_timeout")
}

/** SET_STA_STATE for a peer. */
fun CommandChannel.setStaState(vifId: Int, addr: ByteArray, aid: Int, state: Int) {
    require(addr.size == 6)
    val body = ByteArray(6 + 2 + 2 + 1 + 4)
    System.arraycopy(addr, 0, body, 0, 6)
    body[6] = aid.toByte(); body[7] = (aid shr 8).toByte()
    body[8] = state.toByte(); body[9] = (state shr 8).toByte()
    call(CmdIds.SET_STA_STATE, body, vifId = vifId).requireOk("SET_STA_STATE")
}
