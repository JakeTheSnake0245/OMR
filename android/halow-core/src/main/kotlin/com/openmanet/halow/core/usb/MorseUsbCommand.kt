// SPDX-License-Identifier: GPL-2.0-or-later
//
// Port of struct morse_usb_command / enum morse_usb_command_direction —
// morse_driver tag mm8108-2.2.3, usb.c:95-108.
package com.openmanet.halow.core.usb

/**
 * 12-byte little-endian `{u32 dir, u32 address, u32 length}` sent on the MEM_WR bulk OUT
 * endpoint ahead of every read/write data stage (and alone for RESET).
 */
data class MorseUsbCommand(val dir: Int, val address: Int, val length: Int) {

    fun toBytes(): ByteArray {
        val b = ByteArray(SIZE)
        putLe32(b, 0, dir)
        putLe32(b, 4, address)
        putLe32(b, 8, length)
        return b
    }

    override fun toString(): String =
        "cmd(%s addr=0x%08X len=%d)".format(dirName(dir), address, length)

    companion object {
        /** sizeof(struct morse_usb_command) */
        const val SIZE = 12

        /** MORSE_USB_WRITE */
        const val DIR_WRITE = 0x00

        /** MORSE_USB_READ */
        const val DIR_READ = 0x80

        /** MORSE_USB_RESET (non-destructive reset; address and length are 0) */
        const val DIR_RESET = 0x02

        fun read(address: Int, length: Int) = MorseUsbCommand(DIR_READ, address, length)
        fun write(address: Int, length: Int) = MorseUsbCommand(DIR_WRITE, address, length)
        fun reset() = MorseUsbCommand(DIR_RESET, 0, 0)

        fun fromBytes(b: ByteArray, offset: Int = 0): MorseUsbCommand {
            require(b.size - offset >= SIZE) { "need $SIZE bytes, have ${b.size - offset}" }
            return MorseUsbCommand(getLe32(b, offset), getLe32(b, offset + 4), getLe32(b, offset + 8))
        }

        fun dirName(dir: Int): String = when (dir) {
            DIR_WRITE -> "WRITE"
            DIR_READ -> "READ"
            DIR_RESET -> "RESET"
            else -> "dir=0x%X".format(dir)
        }

        fun putLe32(b: ByteArray, off: Int, v: Int) {
            b[off] = v.toByte()
            b[off + 1] = (v ushr 8).toByte()
            b[off + 2] = (v ushr 16).toByte()
            b[off + 3] = (v ushr 24).toByte()
        }

        fun getLe32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)
    }
}
