// SPDX-License-Identifier: GPL-2.0-or-later
//
// Port of the MM810x USB bus ops — morse_driver tag mm8108-2.2.3, usb.c:
//   morse_usb_cmd            :288-336
//   morse_usb_ndr_reset      :339-372
//   morse_usb_mem_read       :394-465
//   morse_usb_mem_write      :467-538
//   morse_usb_dm_write/read  :540-587
//   morse_usb_reg32_read/wr  :589-616
package com.openmanet.halow.core.usb

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class MorseBus(
    private val usb: RawUsb,
    val endpoints: EndpointMap,
    private val trace: UsbTrace = UsbTrace.None,
    private val timeoutMs: Int = URB_TIMEOUT_MS,
) {
    @Volatile
    private var attached = true

    /** musb->lock: a command and its data stage must never interleave with another thread's. */
    private val lock = ReentrantLock()

    /** Equivalent of clearing MORSE_USB_FLAG_ATTACHED on disconnect (usb.c:174-181). */
    fun markDetached() {
        attached = false
    }

    val isAttached: Boolean get() = attached

    /** usb.c:540 morse_usb_dm_read — splits into <=16 KiB transfers. */
    fun memRead(address: Int, length: Int): ByteArray {
        require(length >= 0) { "length < 0" }
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val chunk = minOf(length - offset, MAX_TRANSFER_SIZE)
            readChunk(address + offset, out, offset, chunk)
            offset += chunk
        }
        return out
    }

    /** usb.c:564 morse_usb_dm_write — splits into <=16 KiB transfers. */
    fun memWrite(address: Int, data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        require(length >= 0 && offset >= 0 && offset + length <= data.size) { "bad range" }
        var done = 0
        while (done < length) {
            val chunk = minOf(length - done, MAX_TRANSFER_SIZE)
            writeChunk(address + done, data, offset + done, chunk)
            done += chunk
        }
    }

    /** usb.c:589 morse_usb_reg32_read: 4-byte mem read, little-endian. */
    fun reg32Read(address: Int): Int =
        MorseUsbCommand.getLe32(memRead(address, 4), 0)

    /** usb.c:604 morse_usb_reg32_write: 4-byte mem write, little-endian. */
    fun reg32Write(address: Int, value: Int) {
        val b = ByteArray(4)
        MorseUsbCommand.putLe32(b, 0, value)
        memWrite(address, b)
    }

    /** usb.c:339 morse_usb_ndr_reset: RESET command, address 0, length 0, no data stage. */
    fun ndrReset() = lock.withLock {
        checkAttached()
        sendCommand(MorseUsbCommand.reset())
    }

    // --- single-transfer primitives -------------------------------------------------------

    /** usb.c:394 morse_usb_mem_read: READ cmd on MEM_WR, then bulk IN `len` bytes on MEM_RD. */
    private fun readChunk(address: Int, dst: ByteArray, dstOffset: Int, len: Int) = lock.withLock {
        checkAttached()
        sendCommand(MorseUsbCommand.read(address, len))

        val buf = ByteArray(len)
        val n = usb.bulkIn(endpoints.memRd, buf, len, timeoutMs)
        if (n < 0) throw MorseUsbException.TransferFailed("bulk IN mem read @0x%08X".format(address), n)
        // The Linux driver copies `size` bytes without checking actual_length; we are stricter.
        if (n != len) throw MorseUsbException.ShortTransfer("bulk IN mem read @0x%08X".format(address), len, n)

        if (trace.enabled) trace.log("RD-DATA: ", buf, len)
        System.arraycopy(buf, 0, dst, dstOffset, len)
    }

    /** usb.c:467 morse_usb_mem_write: WRITE cmd on MEM_WR, then bulk OUT `len` bytes on MEM_WR. */
    private fun writeChunk(address: Int, src: ByteArray, srcOffset: Int, len: Int) = lock.withLock {
        checkAttached()
        sendCommand(MorseUsbCommand.write(address, len))

        val buf = if (srcOffset == 0 && src.size == len) src else src.copyOfRange(srcOffset, srcOffset + len)
        if (trace.enabled) trace.log("WR-DATA: ", buf, len)
        val n = usb.bulkOut(endpoints.memWr, buf, len, timeoutMs)
        if (n < 0) throw MorseUsbException.TransferFailed("bulk OUT mem write @0x%08X".format(address), n)
        if (n != len) throw MorseUsbException.ShortTransfer("bulk OUT mem write @0x%08X".format(address), len, n)
    }

    /** usb.c:288 morse_usb_cmd: 12-byte command on the CMD endpoint (== MEM_WR). */
    private fun sendCommand(cmd: MorseUsbCommand) {
        val bytes = cmd.toBytes()
        if (trace.enabled) trace.log("CMDBUF: ", bytes, bytes.size)
        val n = usb.bulkOut(endpoints.cmd, bytes, bytes.size, timeoutMs)
        if (n < 0) throw MorseUsbException.TransferFailed("command $cmd", n)
        if (n != bytes.size) throw MorseUsbException.ShortTransfer("command $cmd", bytes.size, n)
    }

    private fun checkAttached() {
        if (!attached) throw MorseUsbException.Detached()
    }

    companion object {
        /** usb.c:20 USB_MAX_TRANSFER_SIZE */
        const val MAX_TRANSFER_SIZE = 16 * 1024

        /** usb.c:38 URB_TIMEOUT_MS */
        const val URB_TIMEOUT_MS = 250
    }
}
