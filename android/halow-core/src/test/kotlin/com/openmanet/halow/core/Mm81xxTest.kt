// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.chip.FirmwareNames
import com.openmanet.halow.core.chip.FirmwareVariant
import com.openmanet.halow.core.chip.Mm81xx
import com.openmanet.halow.core.fake.FakeMorseDevice
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.MorseBus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** hw.h:143-175, morse.h:105-118, mm81xx.c:22/462/861. */
class Mm81xxTest {

    @Test
    fun `register address is 0x2d20`() = assertEquals(0x00002d20, Mm81xx.REG_CHIP_ID)

    @Test
    fun `device ids match values derived by hand from the C macros`() {
        // MORSE_DEVICE_ID = id | rev<<8 | type<<12 ; MM81XX_ID=9, revs 6/7/8, FPGA type=1
        assertEquals(0x0609, Mm81xx.MM8108B0_ID)
        assertEquals(0x0709, Mm81xx.MM8108B1_ID)
        assertEquals(0x0809, Mm81xx.MM8108B2_ID)
        assertEquals(0x1609, Mm81xx.MM8108B0_FPGA_ID)
        assertEquals(0x1709, Mm81xx.MM8108B1_FPGA_ID)
        assertEquals(0x1809, Mm81xx.MM8108B2_FPGA_ID)
    }

    @Test
    fun `decode names each accepted id`() {
        val expected = mapOf(
            0x0609 to "MM8108B0", 0x0709 to "MM8108B1", 0x0809 to "MM8108B2",
            0x1609 to "MM8108B0-FPGA", 0x1709 to "MM8108B1-FPGA", 0x1809 to "MM8108B2-FPGA",
        )
        for ((raw, name) in expected) {
            val d = Mm81xx.decode(raw)
            assertTrue(d.accepted, "0x%X".format(raw))
            assertEquals(name, d.hwVersion)
            assertEquals(Mm81xx.FAMILY_ID, d.family)
        }
        assertTrue(Mm81xx.decode(0x1809).isFpga)
        assertFalse(Mm81xx.decode(0x0809).isFpga)
    }

    @Test
    fun `decode splits fields`() {
        val d = Mm81xx.decode(0x1709)
        assertEquals(0x9, d.family)
        assertEquals(0x7, d.rev)
        assertEquals(0x1, d.type)
    }

    @Test
    fun `unknown and foreign ids are rejected like mm81xx_chip_id_matches`() {
        // 0x0609 with junk in the upper bits: C compares the whole u32, so this is NOT a match
        assertFalse(Mm81xx.decode(0x0609 or 0x10000).accepted)
        // MM6108A2 (family 6, rev 4) — handled by mm61xx, not this chip series
        assertFalse(Mm81xx.decode(0x0406).accepted)
        // right family, rev B3 doesn't exist in this driver release
        val d = Mm81xx.decode(0x0909)
        assertFalse(d.accepted)
        assertEquals("unknown", d.hwVersion)
        assertFalse(Mm81xx.decode(0).accepted)
        assertFalse(Mm81xx.decode(-1).accepted)
    }

    @Test
    fun `describe flags rejected ids`() {
        assertTrue(Mm81xx.decode(0x0809).describe().contains("MM8108B2"))
        assertTrue(Mm81xx.decode(0x1234).describe().contains("REJECTED"))
    }

    @Test
    fun `readChipId over the fake device decodes B2`() {
        val map = (EndpointMapper.map(FakeMorseDevice.typicalInterface().endpoints) as EndpointMapResult.Ok).map
        val bus = MorseBus(FakeMorseDevice(map, Mm81xx.MM8108B1_ID), map)
        val d = Mm81xx.readChipId(bus)
        assertEquals("MM8108B1", d.hwVersion)
        assertTrue(d.accepted)
    }

    @Test
    fun `firmware filenames follow mm81xx_get_fw_path`() {
        val b2 = Mm81xx.MM8108B2_ID
        assertEquals("morse/mm8108b2-rl.bin", FirmwareNames.path(b2, FirmwareVariant.SOFTMAC))
        assertEquals("morse/mm8108b2-flm-rl.bin", FirmwareNames.path(b2, FirmwareVariant.FULLMAC))
        assertEquals("morse/mm8108b2-tlm-rl.bin", FirmwareNames.path(b2, FirmwareVariant.THIN_LMAC))
        assertEquals("morse/mm8108b0-flm-rl.bin", FirmwareNames.path(Mm81xx.MM8108B0_ID, FirmwareVariant.FULLMAC))
        // FPGA ids use the same blob names as silicon
        assertEquals("morse/mm8108b1-rl.bin", FirmwareNames.path(Mm81xx.MM8108B1_FPGA_ID, FirmwareVariant.SOFTMAC))
        // unknown rev falls back to upstream's placeholders
        assertEquals("morse/mm81xx??-rl.bin", FirmwareNames.path(0x0909, FirmwareVariant.SOFTMAC))
    }
}
