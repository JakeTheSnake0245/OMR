// SPDX-License-Identifier: GPL-2.0-or-later
//
// YAPS wire formats — morse_driver tag mm8108-2.2.3:
//   delimiter, CRC-7, window sizes, queue ids      yaps_hw.c:15-70, :193-220, :355-377, yaps.h:20-40
//   struct morse_yaps_hw_table                      yaps_hw.h:16-44
//   struct morse_yaps_status_registers              yaps_hw.c:82-108
//   struct morse_buff_skb_header + channels         skb_header.h:146-340
//   morse_validate_skb_checksum                     skbq.c:1642-1680
package com.openmanet.halow.core.yaps

import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.getLe32
import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.putLe32

class YapsException(message: String) : Exception(message)

object Yaps {
    /** YAPS_HW_WINDOW_SIZE_BYTES — the YDS/YSL windows are this big. */
    const val WINDOW_BYTES = 32768

    /** YAPS_MAX_PKT_SIZE_BYTES */
    const val MAX_PKT_BYTES = 16128
    const val PAGE_SIZE = 256
    private const val METADATA_PAGE_COUNT = 1

    /** SW-10556 WAR: one extra page, yaps_hw.c:25. */
    private const val PHANDLE_CORRUPTION_WAR_EXTRA_PAGE = 1

    // enum morse_yaps_to_chip_q (yaps.h:20-26) — also the delimiter "pool id"
    const val TX_Q = 0
    const val CMD_Q = 1
    const val BEACON_Q = 2
    const val MGMT_Q = 3
    const val NUM_TC_Q = 4

    // enum morse_yaps_from_chip_q (yaps.h:28-34)
    const val RX_Q = 4
    const val CMD_RESP_Q = 5
    const val TX_STATUS_Q = 6
    const val AUX_Q = 7

    /** MORSE_INT_YAPS_FC_PKT_WAITING_IRQN / ..._PACKET_FREED_UP_IRQN, yaps_hw.h:13-14 */
    const val IRQ_FC_PKT_WAITING = 0
    const val IRQ_FC_PACKET_FREED_UP = 1

    /** YAPS_CALC_PADDING, yaps_hw.c:38 */
    fun calcPadding(bytes: Int): Int = if (bytes and 3 != 0) 4 - (bytes and 3) else 0

    /** crc7_be_syndrome_table[crc ^ data]: CRC-7 (x^7+x^3+1), kept left-justified in a byte. */
    private fun crc7Byte(crc: Int, data: Int): Int {
        var x = (crc xor data) and 0xFF
        repeat(8) { x = if (x and 0x80 != 0) ((x shl 1) xor 0x12) and 0xFF else (x shl 1) and 0xFF }
        return x
    }

    /** CRC-7/MMC over arbitrary bytes (poly 0x09, init 0): `"123456789"` → 0x75. For tests of [crc7Byte]. */
    internal fun crc7Of(data: ByteArray): Int {
        var c = 0
        for (b in data) c = crc7Byte(c, b.toInt() and 0xFF)
        return c ushr 1
    }

    /** morse_yaps_crc(), yaps_hw.c:193-209: CRC over the low 25 bits of the word. */
    fun crc(word: Int): Int {
        var crc = 0
        var w = word and 0x1ffffff
        repeat(4) {
            crc = crc7Byte(crc, (w ushr 24) and 0xFF)
            w = w shl 8
        }
        return crc ushr 1
    }

    /**
     * morse_yaps_delimiter(), yaps_hw.c:211-221. [sizeBytes] is the packet size *including* its word
     * padding (write_pkts passes `skb->len + padding`), [reservedPageSize] comes from the YAPS table.
     */
    fun delimiter(reservedPageSize: Int, sizeBytes: Int, poolId: Int, irq: Boolean): Int {
        var d = (sizeBytes and 0x3FFF) + reservedPageSize
        d = d or ((calcPadding(sizeBytes) and 0x3) shl 17)
        d = d or ((poolId and 0x7) shl 14)
        d = d or ((if (irq) 1 else 0) shl 19)
        d = d or ((crc(d) and 0x7F) shl 25)
        return d
    }

    fun delimPhandleSize(d: Int) = d and 0x3FFF
    fun delimPoolId(d: Int) = (d ushr 14) and 0x7
    fun delimPadding(d: Int) = (d ushr 17) and 0x3
    fun delimIrq(d: Int) = (d ushr 19) and 0x1
    fun delimCrc(d: Int) = (d ushr 25) and 0x7F

    /** YAPS_DELIM_GET_PKT_SIZE */
    fun delimPktSize(reservedPageSize: Int, d: Int) = (d and 0x3FFF) - reservedPageSize

    /** morse_yaps_is_valid_delimiter(), yaps_hw.c:355-377 */
    fun isValidDelimiter(d: Int): Boolean {
        val size = delimPhandleSize(d)
        val padding = delimPadding(d)
        if (crc(d) != delimCrc(d)) return false
        if (size == 0) return false
        if (size + padding > MAX_PKT_BYTES) return false
        if (calcPadding(size) != padding) return false
        return true
    }

    /** morse_yaps_pages_required(), yaps_hw.c:231-239 */
    fun pagesRequired(sizeBytes: Int, reservedPageSize: Int): Int =
        (sizeBytes + reservedPageSize + PAGE_SIZE - 1) / PAGE_SIZE + METADATA_PAGE_COUNT + PHANDLE_CORRUPTION_WAR_EXTRA_PAGE
}

/** `struct morse_yaps_hw_table`, 36 bytes, from extended-host-table tag 3. */
class YapsTable(
    val flags: Int,
    val yslAddr: Int,
    val ydsAddr: Int,
    val statusRegsAddr: Int,
    val tcTxPoolSize: Int,
    val fcRxPoolSize: Int,
    val tcCmdPoolSize: Int,
    val tcBeaconPoolSize: Int,
    val tcMgmtPoolSize: Int,
    val fcRespPoolSize: Int,
    val fcTxStsPoolSize: Int,
    val fcAuxPoolSize: Int,
    val tcTxQSize: Int,
    val tcCmdQSize: Int,
    val tcBeaconQSize: Int,
    val tcMgmtQSize: Int,
    val fcQSize: Int,
    val fcDoneQSize: Int,
    /** Added to every delimiter's size field (and subtracted on receive). */
    val reservedPageSize: Int,
) {
    fun describe() =
        "YDS=0x%08x YSL=0x%08x status=0x%08x reserved=%d pools[tx=%d cmd=%d bcn=%d mgmt=%d | rx=%d resp=%d sts=%d aux=%d] queues[tx=%d cmd=%d bcn=%d mgmt=%d | fc=%d done=%d]"
            .format(
                ydsAddr, yslAddr, statusRegsAddr, reservedPageSize, tcTxPoolSize, tcCmdPoolSize,
                tcBeaconPoolSize, tcMgmtPoolSize, fcRxPoolSize, fcRespPoolSize, fcTxStsPoolSize,
                fcAuxPoolSize, tcTxQSize, tcCmdQSize, tcBeaconQSize, tcMgmtQSize, fcQSize, fcDoneQSize,
            )

    companion object {
        const val SIZE = 36

        fun parse(b: ByteArray): YapsTable {
            if (b.size < SIZE) throw YapsException("YAPS table too short: ${b.size} < $SIZE")
            fun u8(o: Int) = b[o].toInt() and 0xFF
            fun u16(o: Int) = u8(o) or (u8(o + 1) shl 8)
            return YapsTable(
                flags = u8(0), yslAddr = getLe32(b, 4), ydsAddr = getLe32(b, 8), statusRegsAddr = getLe32(b, 12),
                tcTxPoolSize = u16(16), fcRxPoolSize = u16(18),
                tcCmdPoolSize = u8(20), tcBeaconPoolSize = u8(21), tcMgmtPoolSize = u8(22),
                fcRespPoolSize = u8(23), fcTxStsPoolSize = u8(24), fcAuxPoolSize = u8(25),
                tcTxQSize = u8(26), tcCmdQSize = u8(27), tcBeaconQSize = u8(28), tcMgmtQSize = u8(29),
                fcQSize = u8(30), fcDoneQSize = u8(31), reservedPageSize = u16(32),
            )
        }

        /** Builds the 36-byte struct (used by the fake chip and tests). */
        fun encode(t: YapsTable): ByteArray {
            val b = ByteArray(SIZE)
            b[0] = t.flags.toByte()
            putLe32(b, 4, t.yslAddr); putLe32(b, 8, t.ydsAddr); putLe32(b, 12, t.statusRegsAddr)
            fun p16(o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte() }
            p16(16, t.tcTxPoolSize); p16(18, t.fcRxPoolSize)
            b[20] = t.tcCmdPoolSize.toByte(); b[21] = t.tcBeaconPoolSize.toByte(); b[22] = t.tcMgmtPoolSize.toByte()
            b[23] = t.fcRespPoolSize.toByte(); b[24] = t.fcTxStsPoolSize.toByte(); b[25] = t.fcAuxPoolSize.toByte()
            b[26] = t.tcTxQSize.toByte(); b[27] = t.tcCmdQSize.toByte(); b[28] = t.tcBeaconQSize.toByte()
            b[29] = t.tcMgmtQSize.toByte(); b[30] = t.fcQSize.toByte(); b[31] = t.fcDoneQSize.toByte()
            p16(32, t.reservedPageSize)
            return b
        }
    }
}

/** `struct morse_yaps_status_registers`: 18 little-endian words read from the chip. */
class YapsStatus(private val w: IntArray) {
    val tcTxPoolPages get() = w[0]
    val tcCmdPoolPages get() = w[1]
    val tcBeaconPoolPages get() = w[2]
    val tcMgmtPoolPages get() = w[3]
    val fcRxPoolPages get() = w[4]
    val fcRespPoolPages get() = w[5]
    val fcTxStsPoolPages get() = w[6]
    val fcAuxPoolPages get() = w[7]
    val tcTxPkts get() = w[8]
    val tcCmdPkts get() = w[9]
    val tcBeaconPkts get() = w[10]
    val tcMgmtPkts get() = w[11]
    val fcNumPkts get() = w[12]
    val fcDonePkts get() = w[13]
    val fcRxBytesInQueue get() = w[14]
    val tcDelimCrcFail get() = w[15]
    val lock get() = w[17]

    fun poolPages(tcQueue: Int) = when (tcQueue) { Yaps.TX_Q -> tcTxPoolPages; Yaps.CMD_Q -> tcCmdPoolPages; Yaps.BEACON_Q -> tcBeaconPoolPages; else -> tcMgmtPoolPages }
    fun queuedPkts(tcQueue: Int) = when (tcQueue) { Yaps.TX_Q -> tcTxPkts; Yaps.CMD_Q -> tcCmdPkts; Yaps.BEACON_Q -> tcBeaconPkts; else -> tcMgmtPkts }

    override fun toString() =
        "tc pages[tx=$tcTxPoolPages cmd=$tcCmdPoolPages bcn=$tcBeaconPoolPages mgmt=$tcMgmtPoolPages] pkts[tx=$tcTxPkts cmd=$tcCmdPkts bcn=$tcBeaconPkts mgmt=$tcMgmtPkts] " +
            "fc pkts=$fcNumPkts bytes=$fcRxBytesInQueue done=$fcDonePkts crcFail=$tcDelimCrcFail"

    companion object {
        const val WORDS = 18
        const val SIZE = WORDS * 4
        val EMPTY = YapsStatus(IntArray(WORDS))

        fun parse(b: ByteArray): YapsStatus {
            if (b.size < SIZE) throw YapsException("status registers short read: ${b.size}")
            return YapsStatus(IntArray(WORDS) { getLe32(b, it * 4) })
        }

        fun encode(w: IntArray): ByteArray = ByteArray(SIZE).also { b -> w.forEachIndexed { i, v -> putLe32(b, i * 4, v) } }
    }
}

object SkbChan {
    const val DATA = 0x00
    const val NDP_FRAMES = 0x01
    const val DATA_NOACK = 0x02
    const val BEACON = 0x03
    const val MGMT = 0x04
    const val WIPHY = 0x05
    const val INTERNAL_CRIT_BEACON = 0x80
    const val LOOPBACK = 0xEE
    const val COMMAND = 0xFE
    const val TX_STATUS = 0xFF

    fun name(c: Int) = when (c) {
        DATA -> "data"; NDP_FRAMES -> "ndp"; DATA_NOACK -> "data(noack)"; BEACON -> "beacon"; MGMT -> "mgmt"
        WIPHY -> "wiphy"; LOOPBACK -> "loopback"; COMMAND -> "cmd"; TX_STATUS -> "tx-status"
        else -> "0x%02x".format(c)
    }
}

/** RX status block inside the skb header (`struct morse_skb_rx_status`, 24 bytes). */
class RxStatus(
    val flags: Int,
    val rateCode: Int,
    val rssi: Int,
    val freq100kHz: Int,
    val bssColor: Int,
    val noiseDbm: Int,
    val channelInfo: Int,
    val timestampUs: Long,
) {
    val freqMhz: Double get() = freq100kHz / 10.0
    val error: Boolean get() = flags and 1 != 0
    val decrypted: Boolean get() = flags and 2 != 0
    val fcsIncluded: Boolean get() = flags and 4 != 0
    val ampdu: Boolean get() = flags and 0x10 != 0
    val crcError: Boolean get() = flags and 0x4000 != 0
    val vifId: Int get() = (flags ushr 17) and 0xFF

    override fun toString() = "rx[%.1f MHz rssi=%d noise=%d rate=0x%08x flags=0x%x ts=%d]".format(freqMhz, rssi, noiseDbm, rateCode, flags, timestampUs)
}

/** `struct morse_buff_skb_header`: 40 bytes = 8 fixed + a 32-byte union (tx_info / tx_status / rx_status). */
class SkbHeader(
    val sync: Int,
    val channel: Int,
    val len: Int,
    val offset: Int,
    /** 24-bit XOR checksum (upper<<8 | lower), when the firmware inserts one. */
    val checksum: Int,
    val union: ByteArray,
) {
    val payloadOffset: Int get() = SIZE + offset

    fun rxStatus(): RxStatus {
        fun u8(o: Int) = union[o].toInt() and 0xFF
        fun u16(o: Int) = u8(o) or (u8(o + 1) shl 8)
        var ts = 0L
        for (i in 7 downTo 0) ts = (ts shl 8) or u8(16 + i).toLong()
        return RxStatus(
            flags = getLe32(union, 0), rateCode = getLe32(union, 4), rssi = u16(8).toShort().toInt(),
            freq100kHz = u16(10), bssColor = u8(12), noiseDbm = u8(13).toByte().toInt(), channelInfo = u8(14), timestampUs = ts,
        )
    }

    fun encode(): ByteArray {
        val b = ByteArray(SIZE)
        b[0] = sync.toByte(); b[1] = channel.toByte(); b[2] = len.toByte(); b[3] = (len shr 8).toByte()
        b[4] = offset.toByte(); b[5] = checksum.toByte(); b[6] = (checksum shr 8).toByte(); b[7] = (checksum shr 16).toByte()
        System.arraycopy(union, 0, b, 8, minOf(union.size, 32))
        return b
    }

    companion object {
        const val SIZE = 40

        /** MORSE_SKB_HEADER_SYNC: host→chip and chip→host both use 0xAA. */
        const val SYNC = 0xAA
        const val CHIP_OWNED_SYNC = 0xBB

        fun parse(b: ByteArray, off: Int = 0): SkbHeader {
            if (b.size - off < SIZE) throw YapsException("skb header needs $SIZE bytes, have ${b.size - off}")
            fun u8(o: Int) = b[off + o].toInt() and 0xFF
            return SkbHeader(
                sync = u8(0), channel = u8(1), len = u8(2) or (u8(3) shl 8), offset = u8(4),
                checksum = u8(5) or (u8(6) shl 8) or (u8(7) shl 16),
                union = b.copyOfRange(off + 8, off + SIZE),
            )
        }

        /** A host→chip skb: header (offset 0, no tx_info) + [payload]. Not yet padded to a word. */
        fun txPacket(channel: Int, payload: ByteArray, txInfo: ByteArray? = null): ByteArray {
            val u = ByteArray(32)
            txInfo?.copyInto(u, 0, 0, minOf(32, txInfo.size))
            val h = SkbHeader(SYNC, channel, payload.size, 0, 0, u).encode()
            return h + payload
        }

        /**
         * morse_validate_skb_checksum(), skbq.c:1642-1680. XOR of 32-bit words masked to 24 bits, with the
         * checksum fields zeroed; for data frames on the DATA channel only the skb header, QoS header and CCMP
         * header are covered. [pkt] is the whole skb (header first).
         */
        fun checksumValid(pkt: ByteArray): Boolean {
            if (pkt.size < SIZE) return false
            val h = parse(pkt)
            var len = h.len + SIZE
            if (h.channel == SkbChan.DATA && pkt.size >= SIZE + 2) {
                val fc = (pkt[SIZE].toInt() and 0xFF) or ((pkt[SIZE + 1].toInt() and 0xFF) shl 8)
                val isData = (fc shr 2) and 3 == 2
                if (isData) len = minOf(len, SIZE + QOS_HDR_SIZE + CCMP_HDR_LEN) and 3.inv()
            }
            val copy = pkt.copyOf(minOf(pkt.size, len))
            copy[5] = 0; copy[6] = 0; copy[7] = 0
            return checksumOf(copy, minOf(copy.size, len)) == h.checksum
        }

        /** XOR over [len] bytes (rounded down to words) of a packet whose checksum bytes are already zero. */
        fun checksumOf(pkt: ByteArray, len: Int): Int {
            var x = 0
            var i = 0
            while (i + 4 <= len) { x = x xor getLe32(pkt, i); i += 4 }
            return x and 0x00FFFFFF
        }

        /** Stamp the checksum into a (fully built) packet — what the chip does before sending to the host. */
        fun withChecksum(pkt: ByteArray): ByteArray {
            val out = pkt.copyOf()
            out[5] = 0; out[6] = 0; out[7] = 0
            val h = parse(out)
            var len = h.len + SIZE
            if (h.channel == SkbChan.DATA && out.size >= SIZE + 2) {
                val fc = (out[SIZE].toInt() and 0xFF) or ((out[SIZE + 1].toInt() and 0xFF) shl 8)
                if ((fc shr 2) and 3 == 2) len = minOf(len, SIZE + QOS_HDR_SIZE + CCMP_HDR_LEN) and 3.inv()
            }
            val c = checksumOf(out, minOf(out.size, len))
            out[5] = c.toByte(); out[6] = (c shr 8).toByte(); out[7] = (c shr 16).toByte()
            return out
        }

        /** `QOS_HDR_SIZE`, ipmon.h:46 — 32, whatever sizeof(struct ieee80211_qos_hdr) really is. */
        private const val QOS_HDR_SIZE = 32
        private const val CCMP_HDR_LEN = 8
    }
}
