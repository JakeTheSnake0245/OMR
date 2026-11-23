// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.capture

import com.openmanet.halow.core.yaps.RxStatus
import java.io.OutputStream

/** Classic libpcap writer, link type 127 (IEEE 802.11 + radiotap). */
class PcapWriter(private val out: OutputStream) {
    var packets = 0
        private set

    init {
        le32(0xa1b2c3d4.toInt()); le16(2); le16(4); le32(0); le32(0); le32(65535); le32(LINKTYPE_IEEE802_11_RADIOTAP)
    }

    fun write(timestampUs: Long, radiotap: ByteArray, frame: ByteArray) {
        val len = radiotap.size + frame.size
        le32((timestampUs / 1_000_000).toInt()); le32((timestampUs % 1_000_000).toInt()); le32(len); le32(len)
        out.write(radiotap); out.write(frame)
        packets++
    }

    fun flush() = out.flush()
    fun close() = out.close()

    private fun le16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
    private fun le32(v: Int) { for (i in 0..3) out.write((v ushr (8 * i)) and 0xFF) }

    companion object {
        const val LINKTYPE_IEEE802_11_RADIOTAP = 127
    }
}

/**
 * Radiotap header for one received S1G frame: TSFT, flags, channel, dBm signal, dBm noise, plus the
 * standard S1G TLV (type 32) — the same information morse_driver's monitor.c emits (monitor.c, s1g_radiotap.h).
 */
object Radiotap {
    private const val PRESENT_TSFT = 1 shl 0
    private const val PRESENT_FLAGS = 1 shl 1
    private const val PRESENT_CHANNEL = 1 shl 3
    private const val PRESENT_DBM_ANTSIGNAL = 1 shl 5
    private const val PRESENT_DBM_ANTNOISE = 1 shl 6
    private const val PRESENT_TLVS = 1 shl 28

    private const val FLAG_FCS_AT_END = 0x10
    private const val FLAG_BAD_FCS = 0x40
    private const val CHAN_FLAG_900MHZ = 0x0004 // IEEE80211_CHAN_900MHZ, s1g_radiotap.h:10

    fun build(rx: RxStatus, bandwidthMhz: Int, fcsIncluded: Boolean = rx.fcsIncluded): ByteArray {
        val b = java.io.ByteArrayOutputStream()
        fun u8(v: Int) = b.write(v and 0xFF)
        fun u16(v: Int) { u8(v); u8(v ushr 8) }
        fun u32(v: Int) { u16(v); u16(v ushr 16) }
        fun u64(v: Long) { u32(v.toInt()); u32((v ushr 32).toInt()) }
        fun pad(align: Int) { while (b.size() % align != 0) u8(0) }

        u8(0); u8(0)                                   // version, pad
        u16(0)                                         // length — patched below
        u32(PRESENT_TSFT or PRESENT_FLAGS or PRESENT_CHANNEL or PRESENT_DBM_ANTSIGNAL or PRESENT_DBM_ANTNOISE or PRESENT_TLVS)
        pad(8); u64(rx.timestampUs)                    // TSFT
        u8((if (fcsIncluded) FLAG_FCS_AT_END else 0) or (if (rx.crcError) FLAG_BAD_FCS else 0)) // flags
        pad(2); u16(Math.round(rx.freqMhz).toInt()); u16(CHAN_FLAG_900MHZ) // channel: MHz + flags
        u8(rx.rssi)                                    // dBm antenna signal (s8)
        u8(rx.noiseDbm)                                // dBm antenna noise (s8)

        // S1G TLV: type 32, length 6, known / data1 / data2 (s1g_radiotap.h:20-60)
        pad(4)
        u16(32); u16(6)
        val bwCode = when (bandwidthMhz) { 1 -> 0; 2 -> 1; 4 -> 2; 8 -> 3; 16 -> 4; else -> 5 }
        u16(0x0010 or 0x0040)                          // known: BW, colour
        u16((bwCode shl 8) and 0x0F00)                 // data1: bandwidth
        u16(rx.bssColor and 0x7)                       // data2: BSS colour
        u8(0); u8(0)                                   // pad to 4

        val out = b.toByteArray()
        out[2] = out.size.toByte(); out[3] = (out.size shr 8).toByte()
        return out
    }
}
