// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.capture.MonitorCapture
import com.openmanet.halow.core.capture.PcapWriter
import com.openmanet.halow.core.capture.Radiotap
import com.openmanet.halow.core.capture.S1gFrames
import com.openmanet.halow.core.chip.BcfImage
import com.openmanet.halow.core.chip.FirmwareImage
import com.openmanet.halow.core.chip.Mm81xx
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.fake.FakeMm8108
import com.openmanet.halow.core.fake.FakeMorseDevice
import com.openmanet.halow.core.hostif.Cmd
import com.openmanet.halow.core.hostif.IfType
import com.openmanet.halow.core.hostif.addInterface
import com.openmanet.halow.core.hostif.removeInterface
import com.openmanet.halow.core.hostif.setChannel
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.chip.FakeClock
import com.openmanet.halow.core.yaps.RxStatus
import com.openmanet.halow.core.yaps.SkbChan
import com.openmanet.halow.core.yaps.SkbHeader
import com.openmanet.halow.core.yaps.Yaps
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CaptureTest {

    private class Rig {
        val map = (EndpointMapper.map(FakeMorseDevice.observedInterface().endpoints) as EndpointMapResult.Ok).map
        val dev = FakeMorseDevice(map, Mm81xx.MM8108B2_ID)
        val chip = FakeMm8108(dev, Mm81xx.MM8108B2_ID)
        val hw = MorseHw(MorseBus(dev, map), FakeClock(), MorseHw.Config()) {}
        init { hw.boot(FirmwareImage.parse(TestElf.firmware()), BcfImage.parse(TestElf.bcf())) }
    }

    private fun le32(v: Int) = ByteArray(4) { (v ushr (8 * it)).toByte() }

    /** An S1G beacon (extension frame type 3 / subtype 1) carrying SSID and Mesh ID elements. */
    private fun s1gBeacon(sa: ByteArray, ssid: String?, meshId: String?, compressedSsid: Int? = null): ByteArray {
        val fcLo = 0x1C // pv 0, type 3 (extension), subtype 1
        val fcHi = if (compressedSsid != null) 0x02 else 0x00 // bit 9 = compressed SSID present
        val out = ByteArrayOutputStream()
        out.write(fcLo); out.write(fcHi); out.write(0); out.write(0)           // FC, duration
        out.write(sa)                                                          // SA
        out.write(le32(0x11223344)); out.write(1)                              // timestamp, change sequence
        compressedSsid?.let { out.write(le32(it)) }
        ssid?.let { out.write(0); out.write(it.length); out.write(it.toByteArray()) }
        meshId?.let { out.write(114); out.write(it.length); out.write(it.toByteArray()) }
        return out.toByteArray()
    }

    private fun rxSkb(frame: ByteArray, freq100k: Int = 9250, rssi: Int = -61, flags: Int = 0, ts: Long = 1_700_000_000_000_000L): ByteArray {
        val u = ByteArray(32)
        for (i in 0..3) u[i] = (flags ushr (8 * i)).toByte()
        u[8] = rssi.toByte(); u[9] = 0xFF.toByte()
        u[10] = freq100k.toByte(); u[11] = (freq100k shr 8).toByte()
        u[12] = 3; u[13] = (-92).toByte()
        for (i in 0..7) u[16 + i] = (ts ushr (8 * i)).toByte()
        return SkbHeader.withChecksum(SkbHeader(SkbHeader.SYNC, SkbChan.DATA, frame.size, 0, 0, u).encode() + frame)
    }

    // --- commands ----------------------------------------------------------------------------------

    @Test
    fun `ADD_INTERFACE sends mac and type and returns the vif id from the response header`() {
        val r = Rig()
        val mac = byteArrayOf(0x0c, 0xbf.toByte(), 0x74, 0, 0x2b, 0xe6.toByte())
        val vif = r.hw.commands!!.addInterface(mac, IfType.MON)
        assertEquals(1, vif)
        val c = r.chip.commandsSeen.single { it.messageId == Cmd.ADD_INTERFACE }
        assertContentEquals(mac + le32(3), c.body)
        assertEquals(10, c.body.size)
    }

    @Test
    fun `SET_CHANNEL for ch 46 packs frequency widths and the primary index`() {
        val r = Rig()
        val set = r.hw.commands!!.setChannel(925_000_000, opBwMhz = 2, priBwMhz = 2, pri1MhzIdx = 0)
        val c = r.chip.commandsSeen.single { it.messageId == Cmd.SET_CHANNEL }
        assertContentEquals(le32(925_000_000) + byteArrayOf(2, 2, 0, 0, 1, 0), c.body)
        assertEquals(27.0, set.txPowerDbm) // 108 qdBm
    }

    @Test
    fun `REMOVE_INTERFACE carries the vif id in the header`() {
        val r = Rig()
        r.hw.commands!!.removeInterface(4)
        assertEquals(4, r.chip.commandsSeen.single { it.messageId == Cmd.REMOVE_INTERFACE }.vifId)
    }

    // --- radiotap / pcap --------------------------------------------------------------------------------

    private val rxStatus = RxStatus(flags = 0x4, rateCode = 0, rssi = -61, freq100kHz = 9250, bssColor = 3, noiseDbm = -92, channelInfo = 0, timestampUs = 123456789L)

    @Test
    fun `radiotap header has the right length fields and values`() {
        val rt = Radiotap.build(rxStatus, bandwidthMhz = 2)
        assertEquals(0, rt[0].toInt()); assertEquals(0, rt[1].toInt())
        assertEquals(rt.size, (rt[2].toInt() and 0xFF) or ((rt[3].toInt() and 0xFF) shl 8))
        val present = (0 until 4).fold(0) { a, i -> a or ((rt[4 + i].toInt() and 0xFF) shl (8 * i)) }
        assertEquals((1 shl 0) or (1 shl 1) or (1 shl 3) or (1 shl 5) or (1 shl 6) or (1 shl 28), present)
        // TSFT is 8-aligned at offset 8
        assertEquals(123456789L, (0 until 8).fold(0L) { a, i -> a or ((rt[8 + i].toLong() and 0xFF) shl (8 * i)) })
        assertEquals(0x10, rt[16].toInt() and 0x10) // FCS-included flag (rx flag bit 2)
        assertEquals(925, (rt[18].toInt() and 0xFF) or ((rt[19].toInt() and 0xFF) shl 8))
        assertEquals(-61, rt[22].toInt()); assertEquals(-92, rt[23].toInt())
        // S1G TLV: type 32, length 6, 2 MHz = code 1
        val tlv = rt.size - 12
        assertEquals(32, rt[tlv].toInt()); assertEquals(6, rt[tlv + 2].toInt())
        assertEquals(1, (rt[tlv + 7].toInt() and 0x0F)) // data1 bits 11:8 = bandwidth code
        assertEquals(0, rt.size % 4)
    }

    @Test
    fun `pcap file has a valid global header and records`() {
        val out = ByteArrayOutputStream()
        val w = PcapWriter(out)
        val rt = Radiotap.build(rxStatus, 2)
        w.write(1_700_000_001_500_000L, rt, ByteArray(10) { it.toByte() })
        w.write(1_700_000_002_000_000L, rt, ByteArray(4))
        w.flush()
        val b = out.toByteArray()
        assertEquals(0xa1b2c3d4.toInt(), (0 until 4).fold(0) { a, i -> a or ((b[i].toInt() and 0xFF) shl (8 * i)) })
        assertEquals(127, b[20].toInt()) // linktype
        assertEquals(24 + (16 + rt.size + 10) + (16 + rt.size + 4), b.size)
        assertEquals(2, w.packets)
        // first record: ts_sec / ts_usec / lengths
        assertEquals(1_700_000_001, (0 until 4).fold(0) { a, i -> a or ((b[24 + i].toInt() and 0xFF) shl (8 * i)) })
        assertEquals(500_000, (0 until 4).fold(0) { a, i -> a or ((b[28 + i].toInt() and 0xFF) shl (8 * i)) })
        assertEquals(rt.size + 10, (0 until 4).fold(0) { a, i -> a or ((b[32 + i].toInt() and 0xFF) shl (8 * i)) })
    }

    // --- S1G frame summaries -----------------------------------------------------------------------------

    private val sa = byteArrayOf(0x0c, 0xbf.toByte(), 0x74, 0x00, 0x11, 0x22)

    @Test
    fun `an S1G beacon yields its source, ssid and mesh id`() {
        val s = S1gFrames.summarize(s1gBeacon(sa, "mesh-net", "openmanet"))
        assertEquals("s1g-beacon", s.kind)
        assertEquals("0c:bf:74:00:11:22", s.source)
        assertEquals("mesh-net", s.ssid); assertEquals("openmanet", s.meshId)
    }

    @Test
    fun `a compressed ssid is reported as a crc`() {
        val s = S1gFrames.summarize(s1gBeacon(sa, null, "openmanet", compressedSsid = 0xCAFEBABE.toInt()))
        assertEquals("openmanet", s.meshId)
        assertTrue("0xcafebabe" in s.note)
    }

    @Test
    fun `a management beacon with ie parsing`() {
        val f = ByteArray(36) { 0 }
        f[0] = 0x80.toByte() // mgmt beacon
        System.arraycopy(sa, 0, f, 10, 6); System.arraycopy(sa, 0, f, 16, 6)
        val ies = byteArrayOf(0, 3) + "abc".toByteArray() + byteArrayOf(114, 4) + "mesh".toByteArray()
        val s = S1gFrames.summarize(f + ies)
        assertEquals("mgmt/beacon", s.kind); assertEquals("abc", s.ssid); assertEquals("mesh", s.meshId)
    }

    @Test
    fun `data pv1 control and runt frames are classified`() {
        val data = ByteArray(30); data[0] = 0x88.toByte() // qos data
        assertEquals("data/qos", S1gFrames.summarize(data).kind)
        assertEquals("PV1", S1gFrames.summarize(byteArrayOf(0x01, 0x00, 0, 0)).kind)
        assertEquals("ctl/ack", S1gFrames.summarize(byteArrayOf(0xD4.toByte(), 0x00, 0, 0, 0, 0, 0, 0, 0, 0)).kind)
        assertEquals("runt", S1gFrames.summarize(byteArrayOf(1)).kind)
    }

    @Test
    fun `truncated information elements are ignored instead of crashing`() {
        val bad = byteArrayOf(0, 10, 1, 2) // claims 10, has 2
        assertEquals(0, S1gFrames.ies(bad, 0).size)
    }

    // --- whole capture path over the fake chip -------------------------------------------------------------

    @Test
    fun `frames from the chip flow through yaps into the capture and the pcap`() {
        val r = Rig()
        val pcap = ByteArrayOutputStream()
        val cap = MonitorCapture(pcap, bandwidthMhz = 2)
        r.hw.commands!!.onDataFrame = cap::onFrame

        r.chip.queueFromChip(Yaps.RX_Q, rxSkb(s1gBeacon(sa, "openmanet-ap", "openmanet"), rssi = -58))
        r.chip.queueFromChip(Yaps.RX_Q, rxSkb(s1gBeacon(sa, null, "openmanet"), rssi = -63))
        r.chip.queueFromChip(Yaps.RX_Q, rxSkb(ByteArray(40).also { it[0] = 0x88.toByte(); System.arraycopy(sa, 0, it, 10, 6) }, rssi = -70, flags = 0x4000))
        r.hw.irqHandle()
        cap.close()

        assertEquals(3, cap.frames.get())
        assertEquals(1, cap.crcErrors.get())
        assertEquals(925.0, cap.firstFreqMhz)
        assertEquals(-58, cap.rssiMax); assertEquals(-70, cap.rssiMin)
        assertEquals(2L, cap.kinds()["s1g-beacon"]); assertEquals(1L, cap.kinds()["data/qos"])
        val heard = cap.heard().single()
        assertEquals("0c:bf:74:00:11:22", heard.source)
        assertEquals(3, heard.frames.toInt()); assertEquals("openmanet", heard.meshId); assertEquals("openmanet-ap", heard.ssid)
        assertTrue(pcap.size() > 24 + 3 * 16)
        assertNotNull(cap.report().lines().firstOrNull { "heard 0c:bf:74:00:11:22" in it })
    }

    @Test
    fun `non-rx queues and command packets are not captured`() {
        val cap = MonitorCapture(null, 2)
        val skb = rxSkb(ByteArray(30))
        cap.onFrame(Yaps.TX_STATUS_Q, SkbHeader.parse(skb), skb)
        assertEquals(0, cap.frames.get())
    }
}
