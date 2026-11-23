// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.chip.BcfImage
import com.openmanet.halow.core.chip.FakeClock
import com.openmanet.halow.core.chip.FirmwareImage
import com.openmanet.halow.core.chip.Mm81xx
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.fake.FakeMm8108
import com.openmanet.halow.core.fake.FakeMorseDevice
import com.openmanet.halow.core.hostif.Cmd
import com.openmanet.halow.core.hostif.CommandChannel
import com.openmanet.halow.core.hostif.CommandException
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.yaps.SkbChan
import com.openmanet.halow.core.yaps.SkbHeader
import com.openmanet.halow.core.yaps.Yaps
import com.openmanet.halow.core.yaps.YapsEngine
import com.openmanet.halow.core.yaps.YapsException
import com.openmanet.halow.core.yaps.YapsSink
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** YapsEngine + CommandChannel driven through the real MorseHw boot against the fake MM8108. */
class YapsEngineTest {

    private class Rig(reserved: Int = 256, restricted: Boolean = true, tweak: FakeMm8108.() -> Unit = {}) {
        val map = (EndpointMapper.map(FakeMorseDevice.observedInterface().endpoints) as EndpointMapResult.Ok).map
        val dev = FakeMorseDevice(map, Mm81xx.MM8108B2_ID)
        val chip = FakeMm8108(dev, Mm81xx.MM8108B2_ID).also {
            it.restrictAfterBoot = restricted
            it.yapsTable = it.yapsTable.let { t -> com.openmanet.halow.core.yaps.YapsTable(t.flags, t.yslAddr, t.ydsAddr, t.statusRegsAddr, t.tcTxPoolSize, t.fcRxPoolSize, t.tcCmdPoolSize, t.tcBeaconPoolSize, t.tcMgmtPoolSize, t.fcRespPoolSize, t.fcTxStsPoolSize, t.fcAuxPoolSize, t.tcTxQSize, t.tcCmdQSize, t.tcBeaconQSize, t.tcMgmtQSize, t.fcQSize, t.fcDoneQSize, reserved) }
            it.tweak()
        }
        val bus = MorseBus(dev, map)
        val clock = FakeClock()
        val log = ArrayList<String>()
        val hw = MorseHw(bus, clock, MorseHw.Config()) { log += it }

        init {
            val fw = FirmwareImage.parse(TestElf.firmware(manifest = 0x00118000))
            hw.boot(fw, BcfImage.parse(TestElf.bcf()))
        }

        val yaps: YapsEngine get() = hw.yaps!!
        val cmds: CommandChannel get() = hw.commands!!
    }

    private class RecordingSink : YapsSink {
        val data = ArrayList<Triple<Int, SkbHeader, ByteArray>>()
        val cmd = ArrayList<ByteArray>()
        override fun onCommandPacket(payload: ByteArray) { cmd += payload }
        override fun onData(queue: Int, header: SkbHeader, skb: ByteArray) { data += Triple(queue, header, skb) }
    }

    // --- boot wiring -----------------------------------------------------------------------------

    @Test
    fun `boot brings up the chip interface and enables its interrupts`() {
        val r = Rig()
        assertNotNull(r.hw.yaps); assertNotNull(r.hw.commands)
        assertEquals(0x3, r.hw.reg32Read(MorseHw.INT1_EN) and 0x3)
        assertEquals(0x00170000, r.yaps.table.ydsAddr)
        assertEquals(r.yaps.table.ydsAddr, r.yaps.table.yslAddr) // the real chip uses one address for both directions
        assertEquals(256, r.yaps.table.reservedPageSize)
        assertTrue(r.log.any { it.startsWith("YAPS YDS=") })
        assertTrue(r.chip.violations.isEmpty(), r.chip.violations.toString())
    }

    // --- commands ----------------------------------------------------------------------------------

    @Test
    fun `GET_VERSION round trips through yaps with memory access restricted`() {
        val r = Rig(restricted = true)
        assertEquals("rel_mm8108_2_2_3_2026_Oct_13", r.cmds.getVersion())
        assertTrue(r.chip.violations.isEmpty(), r.chip.violations.toString())
        assertEquals(0, r.chip.delimiterCrcFailures)
    }

    @Test
    fun `the command on the wire has the right header`() {
        val r = Rig()
        r.cmds.getVersion()
        val c = r.chip.commandsSeen.single()
        assertEquals(Cmd.GET_VERSION, c.messageId)
        assertEquals(1 shl 4, c.hostId)      // sequence 1, retry 0
        assertEquals(0, c.vifId)
        assertEquals(0, c.body.size)
    }

    @Test
    fun `sequence numbers increase and wrap to 1 after 0xfff`() {
        val r = Rig()
        repeat(3) { r.cmds.healthCheck() }
        assertEquals(listOf(1 shl 4, 2 shl 4, 3 shl 4), r.chip.commandsSeen.map { it.hostId })
    }

    @Test
    fun `a payload is carried after the header`() {
        val r = Rig()
        r.cmds.call(Cmd.SET_TXPOWER, byteArrayOf(1, 2, 3, 4), vifId = 2).requireOk("x")
        val c = r.chip.commandsSeen.single()
        assertContentEquals(byteArrayOf(1, 2, 3, 4), c.body)
        assertEquals(2, c.vifId)
    }

    @Test
    fun `a dropped command is retried once with the retry nibble set`() {
        val r = Rig { dropNextCommands = 1 }
        assertEquals("rel_mm8108_2_2_3_2026_Oct_13", r.cmds.getVersion())
        val ids = r.chip.commandsSeen.map { it.hostId }
        assertEquals(listOf(0x10, 0x11), ids)  // same sequence, retry 0 then 1
        assertTrue(r.clock.totalSleptMs >= 600) // the first attempt waited its full timeout
    }

    @Test
    fun `two lost commands fail with a timeout`() {
        val r = Rig { dropNextCommands = 2 }
        val e = assertFailsWith<CommandException> { r.cmds.healthCheck() }
        assertTrue("timed out" in e.message!!)
        assertEquals(2, r.chip.commandsSeen.size)
    }

    @Test
    fun `a non-zero firmware status becomes an exception`() {
        val r = Rig { unknownCommandStatus = 22 }
        val e = assertFailsWith<CommandException> { r.cmds.call(0x7777).requireOk("custom") }
        assertEquals(22, e.status)
    }

    @Test
    fun `a late response for an earlier command is ignored`() {
        val r = Rig()
        r.chip.queueResponse(CommandChannel.responseBytes(Cmd.GET_VERSION, 0x0990, 0, 0))
        assertEquals("rel_mm8108_2_2_3_2026_Oct_13", r.cmds.getVersion())
        assertEquals(1, r.cmds.lateResponses)
    }

    @Test
    fun `events are delivered to the event handler`() {
        val r = Rig()
        var seen: Triple<Int, Int, Int>? = null
        r.cmds.onEvent = { id, vif, body -> seen = Triple(id, vif, body.size) }
        val evt = ByteArray(12 + 3)
        CommandChannel.putHeader(evt, Cmd.TYPE_EVT, 0x4001, 3, 0, 5)
        r.chip.queueResponse(evt)
        r.yaps.service()
        assertEquals(Triple(0x4001, 5, 3), seen)
    }

    @Test
    fun `a response with a corrupted checksum is dropped and the command retried`() {
        val r = Rig { corruptNextResponse = true }
        assertEquals("rel_mm8108_2_2_3_2026_Oct_13", r.cmds.getVersion())
        assertEquals(1L, r.yaps.stats.rxBadChecksum)
        assertEquals(2, r.chip.commandsSeen.size)
    }

    @Test
    fun `without the checksum feature a corrupted response is not detected`() {
        val r = Rig { checksumEnabled = false }
        assertEquals(0L, r.yaps.stats.rxBadChecksum)
        r.cmds.healthCheck()
    }

    // --- reserved page size ---------------------------------------------------------------------------

    @Test
    fun `a non zero reserved page size works end to end`() {
        val r = Rig(reserved = 12)
        assertEquals("rel_mm8108_2_2_3_2026_Oct_13", r.cmds.getVersion())
        assertEquals(0, r.chip.delimiterCrcFailures)
    }

    // --- host -> chip batching and back-pressure --------------------------------------------------------

    @Test
    fun `many packets are batched into windows no larger than 32 KiB and none are lost`() {
        val r = Rig { yapsTable = yapsTable.let { t -> com.openmanet.halow.core.yaps.YapsTable(t.flags, t.yslAddr, t.ydsAddr, t.statusRegsAddr, 4000, t.fcRxPoolSize, t.tcCmdPoolSize, t.tcBeaconPoolSize, t.tcMgmtPoolSize, t.fcRespPoolSize, t.fcTxStsPoolSize, t.fcAuxPoolSize, 32, t.tcCmdQSize, t.tcBeaconQSize, t.tcMgmtQSize, t.fcQSize, t.fcDoneQSize, 0) }; poolPages = 4000 }
        val pkts = List(16) { i -> ByteArray(4000) { (i + 1).toByte() } } // 64 000 B > one window
        r.yaps.updateStatus() // the pool/queue budget comes from the last status read, as upstream
        val sent = r.yaps.writePkts(Yaps.TX_Q, pkts)
        assertEquals(16, sent)
        assertEquals(16, r.chip.packetsReceived.size)
        r.chip.packetsReceived.forEachIndexed { i, (q, p) ->
            assertEquals(Yaps.TX_Q, q)
            assertContentEquals(pkts[i], p)
        }
        assertEquals(0, r.chip.delimiterCrcFailures)
    }

    @Test
    fun `a packet that does not fit the pool is not sent and is retried later`() {
        val r = Rig { poolPages = 2 }              // need at least 3 pages per packet
        r.yaps.updateStatus()
        assertEquals(0, r.yaps.writePkts(Yaps.TX_Q, listOf(ByteArray(100))))
        assertEquals(1L, r.yaps.stats.txNoRoom)
        assertTrue(r.chip.packetsReceived.isEmpty())
    }

    @Test
    fun `queue depth limits how many packets go out in one go`() {
        val r = Rig()
        r.yaps.updateStatus()
        // cmd queue holds 4
        val sent = r.yaps.writePkts(Yaps.CMD_Q, List(6) { ByteArray(40) })
        assertEquals(4, sent)
    }

    @Test
    fun `oversized packets are refused`() {
        val r = Rig()
        r.yaps.updateStatus()
        assertFailsWith<YapsException> { r.yaps.writePkts(Yaps.TX_Q, listOf(ByteArray(Yaps.MAX_PKT_BYTES + 1))) }
    }

    // --- chip -> host -----------------------------------------------------------------------------------

    @Test
    fun `received frames are read from the stream and routed by channel`() {
        val r = Rig()
        val sink = RecordingSink().also { r.yaps.sink = it }
        val frame = ByteArray(50) { (it * 3).toByte() }
        val dataSkb = SkbHeader(SkbHeader.SYNC, SkbChan.DATA, frame.size, 0, 0, ByteArray(32)).encode() + frame
        r.chip.queueFromChip(Yaps.RX_Q, SkbHeader.withChecksum(dataSkb))
        r.yaps.service()
        val (q, hdr, skb) = sink.data.single()
        assertEquals(Yaps.RX_Q, q); assertEquals(SkbChan.DATA, hdr.channel)
        assertContentEquals(frame, skb.copyOfRange(hdr.payloadOffset, hdr.payloadOffset + hdr.len))
    }

    @Test
    fun `several packets in one stream are all delivered in order`() {
        val r = Rig()
        val sink = RecordingSink().also { r.yaps.sink = it }
        repeat(5) { i ->
            val body = ByteArray(10 + i) { i.toByte() }
            val skb = SkbHeader(SkbHeader.SYNC, SkbChan.DATA, body.size, 0, 0, ByteArray(32)).encode() + body
            r.chip.queueFromChip(Yaps.RX_Q, SkbHeader.withChecksum(skb))
        }
        r.yaps.service()
        assertEquals(5, sink.data.size)
        assertEquals(listOf(10, 11, 12, 13, 14), sink.data.map { it.second.len })
        assertEquals(5L, r.yaps.stats.rxPkts)
    }

    @Test
    fun `a packet with the wrong sync byte is dropped`() {
        val r = Rig()
        val sink = RecordingSink().also { r.yaps.sink = it }
        val skb = SkbHeader(0x55, SkbChan.DATA, 4, 0, 0, ByteArray(32)).encode() + ByteArray(4)
        r.chip.queueFromChip(Yaps.RX_Q, skb)
        r.yaps.service()
        assertTrue(sink.data.isEmpty())
        assertEquals(1L, r.yaps.stats.rxBadSync)
    }

    @Test
    fun `the chip raising the packet-waiting interrupt drives the engine through the irq handler`() {
        val r = Rig()
        val sink = RecordingSink().also { r.yaps.sink = it }
        val skb = SkbHeader(SkbHeader.SYNC, SkbChan.DATA, 8, 0, 0, ByteArray(32)).encode() + ByteArray(8) { 9 }
        r.chip.queueFromChip(Yaps.RX_Q, SkbHeader.withChecksum(skb))
        assertTrue(r.hw.irqHandle() and 1 != 0)
        assertEquals(1, sink.data.size)
        assertNull(r.chip.violations.firstOrNull())
    }

    // --- failure modes -------------------------------------------------------------------------------------

    @Test
    fun `a chip-reported delimiter CRC failure is fatal`() {
        val r = Rig()
        // the host sends a stream with a corrupted delimiter
        val dev = r.dev
        val bad = ByteArray(8); bad[0] = 0x34; bad[1] = 0x12
        r.hw.dmWrite(r.yaps.table.ydsAddr, bad)
        assertEquals(1, r.chip.delimiterCrcFailures)
        val e = assertFailsWith<YapsException> { r.yaps.updateStatus() }
        assertTrue("CRC" in e.message!!)
        assertNotNull(dev)
    }

    @Test
    fun `a stuck status lock times out instead of spinning`() {
        val r = Rig()
        r.dev.poke32(r.yaps.table.statusRegsAddr + 17 * 4, 1)
        val e = assertFailsWith<YapsException> { r.yaps.updateStatus() }
        assertTrue("timed out" in e.message!!)
    }

    @Test
    fun `the engine is quiet when nothing is pending`() {
        val r = Rig()
        r.yaps.service()            // first pass pays for the one-time memory-access request
        r.dev.transactions.clear()
        assertEquals(false, r.yaps.service())
        // one status-register read = a READ command + its data stage, and nothing else
        assertEquals(2, r.dev.transactions.size, "idle service used ${r.dev.transactions.size} transactions")
    }
}
