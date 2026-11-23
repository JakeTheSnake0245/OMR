// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.chip.Mm81xx
import com.openmanet.halow.core.fake.FakeMorseDevice
import com.openmanet.halow.core.fake.FakeMorseDevice.Tx
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.HexDump
import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.usb.MorseUsbCommand
import com.openmanet.halow.core.usb.MorseUsbException
import com.openmanet.halow.core.usb.RawUsb
import com.openmanet.halow.core.usb.UsbEndpointInfo
import com.openmanet.halow.core.usb.UsbTrace
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** MorseBus driven end-to-end against the fake device (no hardware, no Android). */
class MorseBusTest {

    // Use the endpoint layout of the real dongle (bulk 0x82 IN / 0x02 OUT, no register endpoints).
    private val map = (EndpointMapper.map(FakeMorseDevice.observedInterface().endpoints) as EndpointMapResult.Ok).map

    private class RecordingTrace : UsbTrace {
        override val enabled = true
        val lines = mutableListOf<String>()
        override fun log(tag: String, data: ByteArray, length: Int) {
            lines += tag + HexDump.format(data, length)
        }
    }

    private fun rig(chipId: Int = Mm81xx.MM8108B2_ID, trace: UsbTrace = UsbTrace.None): Pair<FakeMorseDevice, MorseBus> {
        val dev = FakeMorseDevice(map, chipId)
        return dev to MorseBus(dev, map, trace)
    }

    @Test
    fun `reg32 read of the chip id register sends READ cmd then reads 4 bytes`() {
        val (dev, bus) = rig(Mm81xx.MM8108B2_ID)

        assertEquals(0x0809, bus.reg32Read(Mm81xx.REG_CHIP_ID))

        assertEquals(2, dev.transactions.size)
        assertEquals(MorseUsbCommand.read(0x2d20, 4), assertIs<Tx.Command>(dev.transactions[0]).cmd)
        assertContentEquals(byteArrayOf(0x09, 0x08, 0, 0), assertIs<Tx.DataIn>(dev.transactions[1]).data)
    }

    @Test
    fun `reg32 write then read round trips little endian`() {
        val (dev, bus) = rig()
        bus.reg32Write(0x3c00, 0xDEADBEEF.toInt())
        assertContentEquals(byteArrayOf(0xEF.toByte(), 0xBE.toByte(), 0xAD.toByte(), 0xDE.toByte()), dev.peek(0x3c00, 4))
        assertEquals(0xDEADBEEF.toInt(), bus.reg32Read(0x3c00))
    }

    @Test
    fun `memWrite splits at 16 KiB with advancing addresses`() {
        val (dev, bus) = rig()
        val data = ByteArray(40_000) { (it * 31).toByte() }

        bus.memWrite(0x00100000, data)

        val cmds = dev.transactions.filterIsInstance<Tx.Command>().map { it.cmd }
        assertEquals(
            listOf(
                MorseUsbCommand.write(0x00100000, 16384),
                MorseUsbCommand.write(0x00100000 + 16384, 16384),
                MorseUsbCommand.write(0x00100000 + 32768, 40_000 - 32768),
            ),
            cmds,
        )
        assertContentEquals(data, dev.peek(0x00100000, data.size))
    }

    @Test
    fun `memWrite honours source offset`() {
        val (dev, bus) = rig()
        val src = ByteArray(32) { it.toByte() }
        bus.memWrite(0x2000, src, offset = 8, length = 16)
        assertContentEquals(src.copyOfRange(8, 24), dev.peek(0x2000, 16))
    }

    @Test
    fun `memRead splits at 16 KiB and reassembles`() {
        val (dev, bus) = rig()
        val data = ByteArray(33_000) { (it % 251).toByte() }
        dev.poke(0x00200000, data)

        assertContentEquals(data, bus.memRead(0x00200000, data.size))

        val cmds = dev.transactions.filterIsInstance<Tx.Command>().map { it.cmd }
        assertEquals(
            listOf(
                MorseUsbCommand.read(0x00200000, 16384),
                MorseUsbCommand.read(0x00200000 + 16384, 16384),
                MorseUsbCommand.read(0x00200000 + 32768, 232),
            ),
            cmds,
        )
    }

    @Test
    fun `exactly 16 KiB is a single transfer and zero length does nothing`() {
        val (dev, bus) = rig()
        bus.memRead(0x1000, 16384)
        assertEquals(1, dev.transactions.filterIsInstance<Tx.Command>().size)

        dev.transactions.clear()
        bus.memRead(0x1000, 0)
        bus.memWrite(0x1000, ByteArray(0))
        assertTrue(dev.transactions.isEmpty())
    }

    @Test
    fun `ndrReset sends a lone RESET command with no data stage`() {
        val (dev, bus) = rig()
        bus.ndrReset()
        assertEquals(1, dev.resetCount)
        assertEquals(listOf<Tx>(Tx.Command(MorseUsbCommand.reset())), dev.transactions)
    }

    @Test
    fun `timeout on the command is surfaced as TransferFailed`() {
        val (dev, bus) = rig()
        dev.failNextTransfers = 1
        assertIs<MorseUsbException.TransferFailed>(assertFailsWith<MorseUsbException> { bus.reg32Read(Mm81xx.REG_CHIP_ID) })
    }

    @Test
    fun `timeout on the data stage is surfaced as TransferFailed`() {
        val fake = FakeMorseDevice(map)
        // let the command (bulk OUT) through, time out the data-stage bulk IN
        val flaky = object : RawUsb by fake {
            override fun bulkIn(ep: UsbEndpointInfo, buffer: ByteArray, length: Int, timeoutMs: Int): Int = -1
        }
        val bus = MorseBus(flaky, map)
        assertIs<MorseUsbException.TransferFailed>(assertFailsWith<MorseUsbException> { bus.reg32Read(0x2d20) })
        // the READ command did reach the device
        assertEquals(MorseUsbCommand.read(0x2d20, 4), assertIs<Tx.Command>(fake.transactions.single()).cmd)
    }

    @Test
    fun `short read is an error rather than silently padded`() {
        val (dev, bus) = rig()
        dev.shortenNextRead = 1
        val e = assertIs<MorseUsbException.ShortTransfer>(assertFailsWith<MorseUsbException> { bus.reg32Read(0x2d20) })
        assertEquals(4, e.expected)
        assertEquals(3, e.actual)
    }

    @Test
    fun `operations fail with Detached after markDetached`() {
        val (dev, bus) = rig()
        bus.markDetached()
        assertFailsWith<MorseUsbException.Detached> { bus.reg32Read(0x2d20) }
        assertFailsWith<MorseUsbException.Detached> { bus.memWrite(0, ByteArray(4)) }
        assertFailsWith<MorseUsbException.Detached> { bus.ndrReset() }
        assertTrue(dev.transactions.isEmpty())
    }

    @Test
    fun `trace logs CMDBUF then RD-DATA like morse_usb_buff_log`() {
        val trace = RecordingTrace()
        val (_, bus) = rig(trace = trace)
        bus.reg32Read(Mm81xx.REG_CHIP_ID)
        assertEquals(
            listOf("CMDBUF: 80 00 00 00 20 2D 00 00 04 00 00 00", "RD-DATA: 09 08 00 00"),
            trace.lines,
        )
    }

    @Test
    fun `hex dump truncates long buffers`() {
        val s = HexDump.format(ByteArray(100), maxBytes = 4)
        assertEquals("00 00 00 00 ... (+96 bytes)", s)
    }
}
