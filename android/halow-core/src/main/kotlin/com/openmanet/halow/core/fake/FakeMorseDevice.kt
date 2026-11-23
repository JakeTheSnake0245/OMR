// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.fake

import com.openmanet.halow.core.chip.Mm81xx
import com.openmanet.halow.core.usb.EndpointMap
import com.openmanet.halow.core.usb.MorseUsbCommand
import com.openmanet.halow.core.usb.RawUsb
import com.openmanet.halow.core.usb.UsbEndpointInfo
import com.openmanet.halow.core.usb.UsbInterfaceInfo

/**
 * A fake MM810x dongle implemented at the bulk-endpoint level. It speaks the *same* wire
 * protocol as the real chip (12-byte command on MEM_WR, then a data stage), so the real
 * [com.openmanet.halow.core.usb.MorseBus] code runs unchanged against it — in JVM unit tests today
 * and for chip/hostif logic in later phases ("keep a fake/mock transport").
 *
 * Memory is sparse; unwritten bytes read as 0. The chip-ID register is preloaded.
 */
class FakeMorseDevice(
    private val endpoints: EndpointMap,
    chipId: Int = Mm81xx.MM8108B2_ID,
) : RawUsb {

    /** One observed bulk transaction, for assertions. */
    sealed interface Tx {
        data class Command(val cmd: MorseUsbCommand) : Tx
        data class DataOut(val address: Int, val data: ByteArray) : Tx
        data class DataIn(val address: Int, val data: ByteArray) : Tx
    }

    private val memory = HashMap<Int, Byte>()
    val transactions = mutableListOf<Tx>()
    var resetCount = 0
        private set

    // --- fault injection -------------------------------------------------------------------
    /** Next N bulk calls (any endpoint) return -1 as if the URB timed out. */
    var failNextTransfers = 0

    /** Next bulk IN returns this many bytes fewer than asked (short read). */
    var shortenNextRead = 0

    // --- behaviour hooks (used by FakeMm8108 to model the chip behind the memory interface) ----
    /** Called after a WRITE data stage lands in memory. */
    var writeHook: ((address: Int, data: ByteArray) -> Unit)? = null

    /** May substitute the bytes returned for a READ; null = use plain memory. */
    var readHook: ((address: Int, length: Int) -> ByteArray?)? = null

    /** Called when the USB RESET command arrives. */
    var resetHook: (() -> Unit)? = null

    private sealed interface Pending {
        data class Write(val address: Int, val length: Int) : Pending
        data class Read(val address: Int, val length: Int) : Pending
    }

    private var pending: Pending? = null

    init {
        poke32(Mm81xx.REG_CHIP_ID, chipId)
    }

    fun setChipId(chipId: Int) = poke32(Mm81xx.REG_CHIP_ID, chipId)

    fun poke32(address: Int, value: Int) {
        for (i in 0 until 4) memory[address + i] = (value ushr (8 * i)).toByte()
    }

    fun poke(address: Int, data: ByteArray) {
        for (i in data.indices) memory[address + i] = data[i]
    }

    fun peek(address: Int, length: Int): ByteArray =
        ByteArray(length) { memory[address + it] ?: 0 }

    @Synchronized
    override fun bulkOut(ep: UsbEndpointInfo, data: ByteArray, length: Int, timeoutMs: Int): Int {
        if (consumeFault()) return -1
        require(ep == endpoints.memWr) { "fake: unexpected bulk OUT on $ep" }

        when (val p = pending) {
            is Pending.Write -> {
                // Data stage of a WRITE.
                require(length == p.length) { "fake: WRITE data stage is $length bytes, cmd said ${p.length}" }
                val bytes = data.copyOf(length)
                poke(p.address, bytes)
                transactions += Tx.DataOut(p.address, bytes)
                pending = null
                writeHook?.invoke(p.address, bytes)
            }
            is Pending.Read ->
                error("fake: bulk OUT while a READ data stage is still pending (host skipped the IN)")
            null -> {
                require(length == MorseUsbCommand.SIZE) {
                    "fake: expected a ${MorseUsbCommand.SIZE}-byte command, got $length"
                }
                val cmd = MorseUsbCommand.fromBytes(data)
                transactions += Tx.Command(cmd)
                when (cmd.dir) {
                    MorseUsbCommand.DIR_WRITE -> pending = Pending.Write(cmd.address, cmd.length)
                    MorseUsbCommand.DIR_READ -> pending = Pending.Read(cmd.address, cmd.length)
                    MorseUsbCommand.DIR_RESET -> { resetCount++; resetHook?.invoke() }
                    else -> error("fake: unknown command dir 0x%X".format(cmd.dir))
                }
            }
        }
        return length
    }

    @Synchronized
    override fun bulkIn(ep: UsbEndpointInfo, buffer: ByteArray, length: Int, timeoutMs: Int): Int {
        if (consumeFault()) return -1
        require(ep == endpoints.memRd) { "fake: unexpected bulk IN on $ep" }

        val p = pending as? Pending.Read ?: return -1 // nothing queued: real device would time out
        require(length == p.length) { "fake: READ data stage asked for $length bytes, cmd said ${p.length}" }

        val bytes = readHook?.invoke(p.address, p.length) ?: peek(p.address, p.length)
        transactions += Tx.DataIn(p.address, bytes)
        pending = null

        val n = (length - shortenNextRead).coerceAtLeast(0)
        shortenNextRead = 0
        System.arraycopy(bytes, 0, buffer, 0, n)
        return n
    }

    private fun consumeFault(): Boolean {
        if (failNextTransfers > 0) {
            failNextTransfers--
            pending = null
            return true
        }
        return false
    }

    companion object {
        /**
         * The interface exactly as observed on a real Lunpid/Morse dongle (VID:PID 325b:8100,
         * serial MM0000000123, bcdDevice 2.00) by the P0 on-device run: ONE bulk IN, ONE bulk
         * OUT and an 8-byte interrupt IN — i.e. no REG_RD/REG_WR endpoints.
         */
        fun observedInterface(): UsbInterfaceInfo = UsbInterfaceInfo(
            id = 0, alternateSetting = 0,
            interfaceClass = 0xFF, interfaceSubclass = 0xFF, interfaceProtocol = 0x29,
            endpoints = listOf(
                UsbEndpointInfo(0x82, UsbEndpointInfo.TYPE_BULK, 512, 0),
                UsbEndpointInfo(0x02, UsbEndpointInfo.TYPE_BULK, 512, 0),
                UsbEndpointInfo(0x81, UsbEndpointInfo.TYPE_INTERRUPT, 8, 2),
            ),
        )

        /**
         * A synthetic MM810x-style interface with the optional register endpoints present
         * (2 bulk IN, 2 bulk OUT, 1 interrupt IN), to exercise the REG_RD/REG_WR mapping paths.
         * NOT what the real dongle looks like — see [observedInterface].
         */
        fun typicalInterface(): UsbInterfaceInfo = UsbInterfaceInfo(
            id = 0, alternateSetting = 0,
            interfaceClass = 0xFF, interfaceSubclass = 0, interfaceProtocol = 0,
            endpoints = listOf(
                UsbEndpointInfo(0x81, UsbEndpointInfo.TYPE_BULK, 512, 0),
                UsbEndpointInfo(0x01, UsbEndpointInfo.TYPE_BULK, 512, 0),
                UsbEndpointInfo(0x82, UsbEndpointInfo.TYPE_BULK, 512, 0),
                UsbEndpointInfo(0x02, UsbEndpointInfo.TYPE_BULK, 512, 0),
                UsbEndpointInfo(0x83, UsbEndpointInfo.TYPE_INTERRUPT, 8, 4),
            ),
        )
    }
}
