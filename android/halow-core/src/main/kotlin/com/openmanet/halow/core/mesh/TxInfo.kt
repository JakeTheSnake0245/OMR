// SPDX-License-Identifier: GPL-2.0-or-later
//
// Per-frame TX information handed to the firmware in the skb header (struct morse_skb_tx_info, 32 bytes,
// skb_header.h) and the Morse rate code (morse_rate_code.h). Ported from morse_mac_fill_tx_info (mac.c:1039),
// morse_beacon_fill_tx_info (beacon.c:140) — morse_driver tag mm8108-2.2.3.
package com.openmanet.halow.core.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder

object RateCode {
    // enum morse_rate_preamble
    const val PREAMBLE_S1G_LONG = 0
    const val PREAMBLE_S1G_SHORT = 1
    const val PREAMBLE_S1G_1M = 2

    /** enum dot11_bandwidth: 1 MHz = 0, 2 = 1, 4 = 2, 8 = 3, 16 = 4. */
    fun bwIndex(mhz: Int): Int =
        when (mhz) {
            1 -> 0
            2 -> 1
            4 -> 2
            8 -> 3
            16 -> 4
            else -> throw IllegalArgumentException("bad bandwidth $mhz MHz")
        }

    /** MORSE_RATECODE_INIT: PREAMBLE 0xF, MCS 0xF0, NSS 0x700 (index = streams - 1), BW 0x3800. */
    fun init(bwMhz: Int, nssIndex: Int, mcs: Int, preamble: Int): Int =
        (preamble and 0xF) or ((mcs and 0xF) shl 4) or ((nssIndex and 0x7) shl 8) or (bwIndex(bwMhz) shl 11)

    /** The robust rate used for beacons and management frames: MCS0, one stream, at [bwMhz]. */
    fun mcs0(bwMhz: Int): Int = init(bwMhz, 0, 0, if (bwMhz == 1) PREAMBLE_S1G_1M else PREAMBLE_S1G_SHORT)
}

object TxFlags {
    const val NO_ACK = 1 shl 0
    const val NO_REPORT = 1 shl 1
    const val CTL_AMPDU = 1 shl 2
    const val HW_ENCRYPT = 1 shl 3
    const val NO_PS_BUFFER = 1 shl 18
    const val SEND_AFTER_DTIM = 1 shl 22
    const val IMMEDIATE_REPORT = 1 shl 31

    fun vif(id: Int) = (id and 0xFF) shl 4
    fun keyIdx(idx: Int) = (idx and 0x7) shl 12
}

object TxInfo {
    const val SIZE = 32
    const val MAX_RATES = 4

    /** One (rate code, attempts) pair. */
    class Rate(val code: Int, val count: Int)

    fun build(flags: Int, tid: Int, rates: List<Rate>, pktId: Int = 0): ByteArray {
        require(rates.size in 1..MAX_RATES)
        val b = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(flags).putInt(pktId)
        b.put(tid.toByte()).put(0).put(0).put(0) // tid, tid_params, mmss_params, padding
        for (i in 0 until MAX_RATES) {
            val r = rates.getOrNull(i)
            b.putInt(r?.code ?: 0).put((r?.count ?: 0).toByte())
        }
        return b.array()
    }

    /** A beacon: MCS0 at [bwMhz], a single attempt, completion reported straight away. */
    fun beacon(vifId: Int, bwMhz: Int): ByteArray =
        build(TxFlags.vif(vifId) or TxFlags.IMMEDIATE_REPORT, tid = 0, rates = listOf(Rate(RateCode.mcs0(bwMhz), 1)))

    /**
     * A data frame: MCS0 at [bwMhz] to start with, a single attempt for group addressed frames (nobody acknowledges
     * them) and several for unicast. No hardware encryption: the frame is already protected (crypto_in_host).
     */
    fun data(vifId: Int, bwMhz: Int, groupAddressed: Boolean, tid: Int, rates: List<Rate>? = null, pktId: Int = 0): ByteArray =
        build(
            TxFlags.vif(vifId),
            tid = tid and 0xF,
            rates = rates ?: listOf(Rate(RateCode.mcs0(bwMhz), if (groupAddressed) 1 else 4)),
            pktId = pktId,
        )

    /**
     * A management frame: highest TID, not power-save buffered. Whether an ACK is awaited follows from the
     * destination address (NO_ACK is a TX *status* flag, never set on transmit — mac.c:1039), so group frames
     * simply get a single attempt and unicast frames several.
     */
    fun mgmt(vifId: Int, bwMhz: Int, groupAddressed: Boolean): ByteArray =
        build(
            TxFlags.vif(vifId) or TxFlags.NO_PS_BUFFER,
            tid = 7, // MORSE_QOS_TID_UP_HIGHEST
            rates = listOf(Rate(RateCode.mcs0(bwMhz), if (groupAddressed) 1 else 4)),
        )
}
