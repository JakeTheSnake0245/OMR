// SPDX-License-Identifier: GPL-2.0-or-later
//
// Interface and channel commands. Port of morse_cmd_add_if / morse_cmd_rm_if / morse_cmd_set_channel
// (command.c) with the structs in morse_commands.h:272-345, :447-500 — morse_driver tag mm8108-2.2.3.
package com.openmanet.halow.core.hostif

import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.getLe32
import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.putLe32

/** enum morse_cmd_interface_type */
object IfType {
    const val STA = 1
    const val AP = 2
    const val MON = 3
    const val ADHOC = 4
    const val MESH = 5
}

/** The channel the firmware settled on and the TX power it applied. */
class ChannelSet(val txPowerMbm: Int) {
    val txPowerDbm: Double get() = txPowerMbm / 100.0
}

/** ADD_INTERFACE(addr, type) → the firmware's vif id (taken from the response header). */
fun CommandChannel.addInterface(mac: ByteArray, type: Int): Int {
    require(mac.size == 6) { "MAC must be 6 bytes" }
    val body = ByteArray(10)
    System.arraycopy(mac, 0, body, 0, 6)
    putLe32(body, 6, type)
    val r = call(Cmd.ADD_INTERFACE, body).requireOk("ADD_INTERFACE")
    return r.vifId
}

/** REMOVE_INTERFACE for [vifId] (the vif id travels in the command header). */
fun CommandChannel.removeInterface(vifId: Int) {
    call(Cmd.REMOVE_INTERFACE, vifId = vifId).requireOk("REMOVE_INTERFACE")
}

/**
 * SET_CHANNEL. [opFreqHz] is the centre of the operating channel; for a 2 MHz channel with a 2 MHz primary
 * use opBw = priBw = 2 and a 1 MHz index inside it (0). Struct (morse_cmd_req_set_channel): u32 freq,
 * u8 op_bw, u8 pri_bw, u8 pri_1mhz_idx, u8 dot11_mode (0 = 802.11ah), u8 deprecated (always set), u8 off-channel.
 */
fun CommandChannel.setChannel(
    opFreqHz: Int,
    opBwMhz: Int,
    priBwMhz: Int,
    pri1MhzIdx: Int = 0,
    offChannel: Boolean = false,
): ChannelSet {
    val body = ByteArray(10)
    putLe32(body, 0, opFreqHz)
    body[4] = opBwMhz.toByte(); body[5] = priBwMhz.toByte(); body[6] = pri1MhzIdx.toByte()
    body[7] = 0 // MORSE_CMD_DOT11_PROTO_MODE_AH
    body[8] = 1 // __deprecated_reg_tx_power_set: "will always be set"
    body[9] = if (offChannel) 1 else 0
    val r = call(Cmd.SET_CHANNEL, body).requireOk("SET_CHANNEL")
    val qdbm = if (r.body.size >= 4) getLe32(r.body, 0) else 0
    return ChannelSet(qdbm * 25) // QDBM_TO_MBM
}
