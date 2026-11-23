// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.usb.MorseUsbCommand
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** usb.c:95-108: struct morse_usb_command {__le32 dir, address, length} __packed. */
class MorseUsbCommandTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun `size is 12 bytes`() {
        assertEquals(12, MorseUsbCommand.SIZE)
        assertEquals(12, MorseUsbCommand.read(0, 0).toBytes().size)
    }

    @Test
    fun `direction constants match usb c`() {
        assertEquals(0x00, MorseUsbCommand.DIR_WRITE)
        assertEquals(0x80, MorseUsbCommand.DIR_READ)
        assertEquals(0x02, MorseUsbCommand.DIR_RESET)
    }

    @Test
    fun `chip id read command is little endian`() {
        // READ 4 bytes at 0x00002d20
        assertContentEquals(
            bytes(0x80, 0, 0, 0, 0x20, 0x2d, 0, 0, 0x04, 0, 0, 0),
            MorseUsbCommand.read(0x2d20, 4).toBytes(),
        )
    }

    @Test
    fun `write command packs dir 0 and full 32 bit address`() {
        assertContentEquals(
            bytes(0, 0, 0, 0, 0x78, 0x56, 0x34, 0x12, 0x00, 0x40, 0, 0),
            MorseUsbCommand.write(0x12345678, 0x4000).toBytes(),
        )
    }

    @Test
    fun `address with top bit set is not sign mangled`() {
        assertContentEquals(
            bytes(0x80, 0, 0, 0, 0xEF.toInt(), 0xBE.toInt(), 0xAD.toInt(), 0xDE.toInt(), 0x10, 0, 0, 0),
            MorseUsbCommand.read(0xDEADBEEF.toInt(), 16).toBytes(),
        )
    }

    @Test
    fun `reset is dir 2 with zero address and length`() {
        assertContentEquals(
            bytes(2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            MorseUsbCommand.reset().toBytes(),
        )
    }

    @Test
    fun `round trip`() {
        val c = MorseUsbCommand(MorseUsbCommand.DIR_READ, 0x00C00000, 16384)
        assertEquals(c, MorseUsbCommand.fromBytes(c.toBytes()))
    }

    @Test
    fun `fromBytes honours offset and rejects short input`() {
        val padded = bytes(0xAA) + MorseUsbCommand.write(0x1000, 8).toBytes()
        assertEquals(MorseUsbCommand.write(0x1000, 8), MorseUsbCommand.fromBytes(padded, 1))
        assertFailsWith<IllegalArgumentException> { MorseUsbCommand.fromBytes(ByteArray(11)) }
    }
}
