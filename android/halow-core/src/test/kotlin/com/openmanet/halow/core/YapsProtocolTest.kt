// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.yaps.RxStatus
import com.openmanet.halow.core.yaps.SkbChan
import com.openmanet.halow.core.yaps.SkbHeader
import com.openmanet.halow.core.yaps.Yaps
import com.openmanet.halow.core.yaps.YapsException
import com.openmanet.halow.core.yaps.YapsStatus
import com.openmanet.halow.core.yaps.YapsTable
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** yaps_hw.c delimiter/CRC, yaps_hw.h table, status registers, skb_header.h. */
class YapsProtocolTest {

    @Test
    fun `crc7 matches the published CRC-7 MMC check value`() {
        // CRC-7/MMC (poly 0x09, init 0, no reflection, xorout 0): check("123456789") == 0x75
        assertEquals(0x75, Yaps.crc7Of("123456789".toByteArray()))
    }

    @Test
    fun `delimiter fields round trip`() {
        val d = Yaps.delimiter(reservedPageSize = 0, sizeBytes = 52, poolId = Yaps.CMD_Q, irq = true)
        assertEquals(52, Yaps.delimPhandleSize(d))
        assertEquals(Yaps.CMD_Q, Yaps.delimPoolId(d))
        assertEquals(0, Yaps.delimPadding(d)) // 52 is already word aligned
        assertEquals(1, Yaps.delimIrq(d))
        assertTrue(Yaps.isValidDelimiter(d))
    }

    @Test
    fun `the reserved page size is added on transmit and subtracted on receive`() {
        val d = Yaps.delimiter(reservedPageSize = 8, sizeBytes = 100, poolId = Yaps.TX_Q, irq = false)
        assertEquals(108, Yaps.delimPhandleSize(d))
        assertEquals(100, Yaps.delimPktSize(8, d))
    }

    @Test
    fun `padding is computed from the size field`() {
        val d = Yaps.delimiter(0, 51, Yaps.TX_Q, false)
        assertEquals(1, Yaps.delimPadding(d))
        assertTrue(Yaps.isValidDelimiter(d))
        assertEquals(0, Yaps.calcPadding(52)); assertEquals(3, Yaps.calcPadding(53)); assertEquals(2, Yaps.calcPadding(2))
    }

    @Test
    fun `crc only covers the low 25 bits so it can be stored in the top 7`() {
        val d = Yaps.delimiter(0, 64, Yaps.MGMT_Q, true)
        assertEquals(Yaps.crc(d), Yaps.delimCrc(d))
        assertEquals(Yaps.crc(d and 0x1ffffff), Yaps.crc(d))
    }

    @Test
    fun `any single bit flip in a delimiter is detected`() {
        val d = Yaps.delimiter(0, 200, Yaps.TX_Q, true)
        for (bit in 0 until 32) assertFalse(Yaps.isValidDelimiter(d xor (1 shl bit)), "bit $bit flip went undetected")
    }

    @Test
    fun `invalid delimiters`() {
        assertFalse(Yaps.isValidDelimiter(0))                                   // end-of-stream marker, size 0
        val tooBig = Yaps.delimiter(0, Yaps.MAX_PKT_BYTES + 4, Yaps.TX_Q, false)
        assertFalse(Yaps.isValidDelimiter(tooBig))
        // wrong padding for the size
        var d = Yaps.delimiter(0, 52, Yaps.TX_Q, false) or (1 shl 17)
        d = (d and (0x7F shl 25).inv()) or (Yaps.crc(d) shl 25)
        assertFalse(Yaps.isValidDelimiter(d))
    }

    @Test
    fun `pages required matches the driver formula`() {
        // ceil((size+reserved)/256) + 1 metadata page + 1 workaround page
        assertEquals(1 + 1 + 1, Yaps.pagesRequired(52, 0))
        assertEquals(1 + 1 + 1, Yaps.pagesRequired(256, 0))
        assertEquals(2 + 1 + 1, Yaps.pagesRequired(257, 0))
        assertEquals(2 + 1 + 1, Yaps.pagesRequired(250, 8))
    }

    @Test
    fun `yaps table is 36 bytes and round trips`() {
        val t = YapsTable(0, 0x178000, 0x170000, 0x160000, 200, 150, 8, 4, 8, 6, 5, 3, 16, 4, 2, 8, 32, 31, 12)
        val raw = YapsTable.encode(t)
        assertEquals(36, raw.size)
        val back = YapsTable.parse(raw)
        assertEquals(0x178000, back.yslAddr); assertEquals(0x170000, back.ydsAddr); assertEquals(0x160000, back.statusRegsAddr)
        assertEquals(200, back.tcTxPoolSize); assertEquals(150, back.fcRxPoolSize)
        assertEquals(8, back.tcCmdPoolSize); assertEquals(16, back.tcTxQSize); assertEquals(31, back.fcDoneQSize)
        assertEquals(12, back.reservedPageSize)
        assertFailsWith<YapsException> { YapsTable.parse(ByteArray(35)) }
    }

    @Test
    fun `status registers are 18 words`() {
        assertEquals(72, YapsStatus.SIZE)
        val w = IntArray(18) { it + 1 }
        val s = YapsStatus.parse(YapsStatus.encode(w))
        assertEquals(1, s.tcTxPoolPages); assertEquals(9, s.tcTxPkts); assertEquals(13, s.fcNumPkts)
        assertEquals(15, s.fcRxBytesInQueue); assertEquals(16, s.tcDelimCrcFail); assertEquals(18, s.lock)
        assertEquals(2, s.poolPages(Yaps.CMD_Q)); assertEquals(10, s.queuedPkts(Yaps.CMD_Q))
        assertFailsWith<YapsException> { YapsStatus.parse(ByteArray(71)) }
    }

    @Test
    fun `skb header is 40 bytes and a tx packet is header plus payload`() {
        val payload = ByteArray(12) { it.toByte() }
        val pkt = SkbHeader.txPacket(SkbChan.COMMAND, payload)
        assertEquals(40 + 12, pkt.size)
        assertEquals(0xAA, pkt[0].toInt() and 0xFF)
        assertEquals(0xFE, pkt[1].toInt() and 0xFF)
        assertEquals(12, (pkt[2].toInt() and 0xFF) or ((pkt[3].toInt() and 0xFF) shl 8))
        assertEquals(0, pkt[4].toInt())
        assertContentEquals(payload, pkt.copyOfRange(40, 52))
    }

    @Test
    fun `skb header parse honours len and offset`() {
        val h = SkbHeader(SkbHeader.SYNC, SkbChan.DATA, 300, 6, 0x123456, ByteArray(32))
        val back = SkbHeader.parse(h.encode())
        assertEquals(SkbChan.DATA, back.channel); assertEquals(300, back.len); assertEquals(6, back.offset)
        assertEquals(0x123456, back.checksum); assertEquals(46, back.payloadOffset)
    }

    @Test
    fun `rx status decodes rssi frequency and timestamp`() {
        val u = ByteArray(32)
        fun p32(o: Int, v: Int) { for (i in 0..3) u[o + i] = (v ushr (8 * i)).toByte() }
        p32(0, 0x4002); p32(4, 0x11223344)
        u[8] = 0x9C.toByte(); u[9] = 0xFF.toByte()        // rssi = -100 (s16)
        u[10] = 0x5A; u[11] = 0x24                          // 9306 -> 930.6 MHz
        u[12] = 7; u[13] = 0xA6.toByte(); u[14] = 0x0B      // bss colour 7, noise -90, channel_info
        for (i in 0..7) u[16 + i] = (i + 1).toByte()
        val rx: RxStatus = SkbHeader(SkbHeader.SYNC, SkbChan.DATA, 0, 0, 0, u).rxStatus()
        assertEquals(-100, rx.rssi); assertEquals(930.6, rx.freqMhz); assertEquals(7, rx.bssColor)
        assertEquals(-90, rx.noiseDbm); assertEquals(0x0807060504030201L, rx.timestampUs)
        assertTrue(rx.crcError); assertFalse(rx.error)
    }

    @Test
    fun `checksum is stamped and detects corruption`() {
        val raw = SkbHeader.txPacket(SkbChan.COMMAND, ByteArray(20) { (it * 7).toByte() })
        val stamped = SkbHeader.withChecksum(raw)
        assertTrue(SkbHeader.checksumValid(stamped))
        val bad = stamped.copyOf(); bad[45] = (bad[45].toInt() xor 1).toByte()
        assertFalse(SkbHeader.checksumValid(bad))
        // an unstamped packet (checksum 0) is only valid if the xor happens to be 0
        assertFalse(SkbHeader.checksumValid(raw))
    }

    @Test
    fun `on the data channel only the headers are covered for data frames`() {
        // 802.11 data frame (type 2): frame control 0x0008 at the start of the payload
        val payload = ByteArray(200) { 0x11 }; payload[0] = 0x08; payload[1] = 0x00
        val stamped = SkbHeader.withChecksum(SkbHeader.txPacket(SkbChan.DATA, payload))
        assertTrue(SkbHeader.checksumValid(stamped))
        // corrupting the body beyond skb hdr + QoS hdr(32) + CCMP hdr(8) = 80 bytes is NOT detected for data frames…
        val tailBad = stamped.copyOf(); tailBad[150] = 0x77
        assertTrue(SkbHeader.checksumValid(tailBad))
        // …but corrupting inside the covered region is
        val headBad = stamped.copyOf(); headBad[60] = 0x77
        assertFalse(SkbHeader.checksumValid(headBad))
    }

    @Test
    fun `queue and channel constants match the driver`() {
        assertEquals(listOf(0, 1, 2, 3), listOf(Yaps.TX_Q, Yaps.CMD_Q, Yaps.BEACON_Q, Yaps.MGMT_Q))
        assertEquals(listOf(4, 5, 6, 7), listOf(Yaps.RX_Q, Yaps.CMD_RESP_Q, Yaps.TX_STATUS_Q, Yaps.AUX_Q))
        assertEquals(0xFE, SkbChan.COMMAND); assertEquals(0xFF, SkbChan.TX_STATUS); assertEquals(0, SkbChan.DATA)
        assertEquals(32768, Yaps.WINDOW_BYTES); assertEquals(16128, Yaps.MAX_PKT_BYTES)
    }
}
