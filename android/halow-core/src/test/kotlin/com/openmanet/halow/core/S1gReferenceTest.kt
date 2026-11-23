// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.s1g.Cap
import com.openmanet.halow.core.s1g.ChipCapabilities
import com.openmanet.halow.core.s1g.FcBssBw
import com.openmanet.halow.core.s1g.S1gBeaconCompat
import com.openmanet.halow.core.s1g.S1gCapabilities
import com.openmanet.halow.core.s1g.S1gCapabilityOptions
import com.openmanet.halow.core.s1g.S1gOperatingChannel
import com.openmanet.halow.core.s1g.S1gOperation
import com.openmanet.halow.core.s1g.S1gPlan
import com.openmanet.halow.core.s1g.S1gShortBeaconInterval
import com.openmanet.halow.core.s1g.S1gStaType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class S1gReferenceTest {

    // --- channel plan (hostap morse.c us1..us4) ----------------------------------------------------------------

    @Test
    fun `US classes carry the Morse local and global numbers`() {
        assertEquals(listOf(1 to 68, 2 to 69, 3 to 70, 4 to 71), S1gPlan.classes.map { it.localClass to it.globalClass })
        assertEquals(listOf(1, 2, 4, 8), S1gPlan.classes.map { it.widthMhz })
        assertTrue(S1gPlan.classes.all { it.startKhz == 902_000 })
    }

    @Test
    fun `channel numbers become centre frequencies at 500 kHz spacing`() {
        assertEquals(925_000, S1gPlan.classFor("US", 2, 46)!!.centreKhz(46))
        assertEquals(924_000, S1gPlan.classFor("US", 8, 44)!!.centreKhz(44)) // the 8 MHz channel wpa_supplicant logged
        assertEquals(902_500, S1gPlan.classFor("US", 1, 1)!!.centreKhz(1))
        assertEquals(927_500, S1gPlan.classFor("US", 1, 51)!!.centreKhz(51))
    }

    @Test
    fun `each US channel number belongs to exactly one width`() {
        val seen = HashMap<Int, Int>()
        for (c in S1gPlan.classes) for (ch in c.channels) assertNull(seen.put(ch, c.widthMhz), "channel $ch appears twice")
        assertEquals(26 + 13 + 6 + 3, seen.size)
        assertEquals(listOf(12, 28, 44), S1gPlan.channels("US", 8))
        assertEquals(listOf(8, 16, 24, 32, 40, 48), S1gPlan.channels("US", 4))
    }

    @Test
    fun `class lookup works with local or global numbers and checks country and channel`() {
        assertEquals(2, S1gPlan.resolveClass(69, "US", 46)!!.localClass) // global
        assertEquals(2, S1gPlan.resolveClass(2, "US", 46)!!.localClass) // local
        assertNull(S1gPlan.resolveClass(71, "US", 46)) // 46 is not an 8 MHz channel
        assertNull(S1gPlan.resolveClass(69, "XX", 46))
        assertNull(S1gPlan.resolveClass(5, "US", 46)) // no such class
        assertNull(S1gPlan.classFor("US", 4, 46))
        assertEquals(4, S1gPlan.classFor("ca", 8, 28)!!.localClass) // case-insensitive, Canada shares the plan
    }

    @Test
    fun `a frequency maps back to its channel only on the plan`() {
        val us2 = S1gPlan.localClass(2)!!
        assertEquals(46, S1gPlan.channelAt(us2, 925_000))
        assertNull(S1gPlan.channelAt(us2, 925_500)) // channel 47 is not a 2 MHz channel
        assertNull(S1gPlan.channelAt(us2, 925_100))
        assertNull(S1gPlan.channelAt(us2, 902_000))
    }

    @Test
    fun `primary channel arithmetic matches morse_calculate_primary_s1g_channel`() {
        // 2 MHz operating
        assertEquals(45, S1gPlan.primaryChannel(2, 1, 46, 0))
        assertEquals(47, S1gPlan.primaryChannel(2, 1, 46, 1))
        assertEquals(46, S1gPlan.primaryChannel(2, 2, 46, 0))
        // 4 MHz operating: ((2 * idx) - 3) + op for a 1 MHz primary, ((idx / 2) * 4) - 2 + op for 2 MHz
        assertEquals(37, S1gPlan.primaryChannel(4, 1, 40, 0))
        assertEquals(43, S1gPlan.primaryChannel(4, 1, 40, 3))
        assertEquals(38, S1gPlan.primaryChannel(4, 2, 40, 0))
        assertEquals(42, S1gPlan.primaryChannel(4, 2, 40, 2))
        // 8 MHz operating
        assertEquals(37, S1gPlan.primaryChannel(8, 1, 44, 0))
        assertEquals(51, S1gPlan.primaryChannel(8, 1, 44, 7))
        assertEquals(38, S1gPlan.primaryChannel(8, 2, 44, 0))
        assertEquals(50, S1gPlan.primaryChannel(8, 2, 44, 6))
        // 1 MHz operating: the channel itself
        assertEquals(7, S1gPlan.primaryChannel(1, 1, 7, 0))
        assertFailsWith<IllegalArgumentException> { S1gPlan.primaryChannel(16, 1, 30, 0) }
    }

    @Test
    fun `primary index is bounded by the operating width`() {
        assertTrue(S1gPlan.isValidPrimaryIndex(8, 7))
        assertTrue(!S1gPlan.isValidPrimaryIndex(8, 8))
        assertTrue(S1gPlan.isValidPrimaryIndex(2, 1))
        assertTrue(!S1gPlan.isValidPrimaryIndex(2, 2))
        assertTrue(!S1gPlan.isValidPrimaryIndex(1, 1))
    }

    // --- derived operating channel ----------------------------------------------------------------------------

    @Test
    fun `the HD01 channel derives everything the Linux stack and the HD01 beacon agree on`() {
        val ch = S1gOperatingChannel.create("US", 46, 2, 1, 0)
        assertEquals(2, ch.opClass)
        assertEquals(69, ch.globalOpClass)
        assertEquals(925_000, ch.freqKhz)
        assertEquals(45, ch.primaryChannel)
        assertEquals(68, ch.primaryGlobalOpClass) // the 1 MHz primary lives in the 1 MHz class
        assertEquals(0x0000, ch.fcBssBwBits) // 1 MHz inside 2 MHz
        assertEquals(ch, S1gOperatingChannel.fromFrequency("US", 925_000, 2, 1, 0))
    }

    @Test
    fun `invalid channels are refused with a reason`() {
        assertEquals(
            true, runCatching { S1gOperatingChannel.create("US", 46, 4, 2, 0) }.exceptionOrNull()!!.message!!.contains("not a valid 4 MHz"),
        )
        assertFailsWith<IllegalArgumentException> { S1gOperatingChannel.create("XX", 46, 2, 1, 0) }
        assertFailsWith<IllegalArgumentException> { S1gOperatingChannel.create("US", 46, 2, 4, 0) } // primary > 2 MHz
        assertFailsWith<IllegalArgumentException> { S1gOperatingChannel.create("US", 46, 2, 1, 2) } // idx out of range
        assertFailsWith<IllegalArgumentException> { S1gOperatingChannel.fromFrequency("US", 925_500, 2, 1, 0) }
    }

    @Test
    fun `every valid channel width and primary combination in the plan is self-consistent`() {
        var combos = 0
        for (cls in S1gPlan.classes) for (channel in cls.channels) for (prim in listOf(1, 2)) {
            if (prim > cls.widthMhz) continue
            for (idx in 0 until cls.widthMhz) {
                val ch = S1gOperatingChannel.create("US", channel, cls.widthMhz, prim, idx)
                combos++
                // the primary channel is a real channel of the primary width, inside the operating channel
                val primClass = assertNotNull(S1gPlan.classFor("US", prim, ch.primaryChannel), "$ch has no primary class")
                val lo = cls.centreKhz(channel) - cls.widthMhz * 500
                val hi = cls.centreKhz(channel) + cls.widthMhz * 500
                val pf = primClass.centreKhz(ch.primaryChannel)
                assertTrue(pf - prim * 500 >= lo && pf + prim * 500 <= hi, "$ch primary $pf outside [$lo,$hi]")
                // the S1G Operation element round-trips
                val op = S1gOperation.parse(S1gOperation.of(ch).toBytes())
                assertEquals(prim, op.primBwMhz); assertEquals(cls.widthMhz, op.opBwMhz)
                assertEquals(idx % 2 == 1, op.primaryUpper)
                assertEquals(ch.opClass, op.opClass); assertEquals(ch.primaryChannel, op.primaryChannel); assertEquals(channel, op.centreChannel)
                // frequency <-> channel is a bijection
                assertEquals(ch, S1gOperatingChannel.fromFrequency("US", ch.freqKhz, cls.widthMhz, prim, idx))
                ch.fcBssBwBits // defined for every combination
            }
        }
        assertTrue(combos > 100, "swept only $combos combinations")
    }

    // --- element encodings -------------------------------------------------------------------------------------

    @Test
    fun `S1G operation bytes for the HD01 channel`() {
        val ch = S1gOperatingChannel.create("US", 46, 2, 1, 0)
        assertContentEquals(hex("03022d2ec4cc"), S1gOperation.of(ch).toBytes())
        val upper = S1gOperatingChannel.create("US", 46, 2, 1, 1)
        assertEquals(0x23, S1gOperation.of(upper).toBytes()[0].toInt()) // location bit set
        val wide = S1gOperatingChannel.create("US", 40, 4, 2, 2)
        assertContentEquals(hex("0603" + "2a28" + "c4cc"), S1gOperation.of(wide).toBytes())
    }

    @Test
    fun `BSS bandwidth frame control encodings`() {
        assertEquals(0x0000, FcBssBw.bits(1, 2)) // observed on an HD01: 1 MHz primary in a 2 MHz BSS
        assertEquals(0x0800, FcBssBw.bits(2, 2))
        assertEquals(0x0800, FcBssBw.bits(1, 1))
        assertEquals(0x1000, FcBssBw.bits(1, 4)); assertEquals(0x1800, FcBssBw.bits(2, 4))
        assertEquals(0x2000, FcBssBw.bits(1, 8)); assertEquals(0x2800, FcBssBw.bits(2, 8))
        assertEquals(0x3000, FcBssBw.bits(1, 16)); assertEquals(0x3800, FcBssBw.bits(2, 16))
        assertFailsWith<IllegalArgumentException> { FcBssBw.bits(4, 2) }
    }

    @Test
    fun `compatibility and short beacon interval elements`() {
        assertContentEquals(hex("5000e80300000000"), S1gBeaconCompat.body(0x50, 1000, 1, 0))
        assertContentEquals(hex("5000d007" + "01000000"), S1gBeaconCompat.body(0x50, 1000, 2, 1)) // interval = TU x DTIM
        assertContentEquals(hex("e803"), S1gShortBeaconInterval.body(1000))
    }

    // --- S1G capabilities derived from chip flags --------------------------------------------------------------

    @Test
    fun `an HD01's capabilities element is reproduced from its chip flags`() {
        assertContentEquals(TestProfiles.hd01CapsBytes, S1gCapabilities.build(TestProfiles.hd01Caps))
    }

    @Test
    fun `the supported channel width tracks the widest supported width`() {
        fun w(vararg c: Cap) = (S1gCapabilities.build(ChipCapabilities.of(*c))[0].toInt() and 0xC0) shr 6
        assertEquals(0, w(Cap.MHZ_2))
        assertEquals(1, w(Cap.MHZ_2, Cap.MHZ_4))
        assertEquals(2, w(Cap.MHZ_2, Cap.MHZ_4, Cap.MHZ_8))
        assertEquals(3, w(Cap.MHZ_2, Cap.MHZ_4, Cap.MHZ_8, Cap.MHZ_16))
    }

    @Test
    fun `MCS and stream support land in the supported MCS NSS set`() {
        val one = S1gCapabilities.build(ChipCapabilities.of(Cap.MHZ_2))
        assertContentEquals(hex("fd00fa0100"), one.copyOfRange(10, 15)) // 1 stream, MCS 0-8 (map 0xfd)
        val mcs9 = S1gCapabilities.build(ChipCapabilities.of(Cap.MHZ_2, Cap.MCS9))
        assertEquals(0xfe, mcs9[10].toInt() and 0xFF) // 1 stream, MCS 0-9 (entry 2)
        val mcs8 = S1gCapabilities.build(ChipCapabilities.of(Cap.MHZ_2, Cap.MCS8)) // driver: MCS8 or MCS9 -> "0-9"
        assertEquals(0xfe, mcs8[10].toInt() and 0xFF)
        val two = S1gCapabilities.build(ChipCapabilities.of(Cap.MHZ_2, Cap.SS_2))
        assertEquals(0xf5, two[10].toInt() and 0xFF) // streams 1 and 2: entry 1; 3 and 4: none
    }

    @Test
    fun `station type follows the chip, or the option when the chip supports both`() {
        fun t(opts: S1gCapabilityOptions, vararg c: Cap) = (S1gCapabilities.build(ChipCapabilities.of(*c), opts)[4].toInt() and 0xC0) shr 6
        assertEquals(1, t(S1gCapabilityOptions(), Cap.STA_TYPE_SENSOR))
        assertEquals(2, t(S1gCapabilityOptions(), Cap.STA_TYPE_NON_SENSOR))
        assertEquals(2, t(S1gCapabilityOptions(staType = S1gStaType.NON_SENSOR), Cap.STA_TYPE_SENSOR, Cap.STA_TYPE_NON_SENSOR))
        assertEquals(1, t(S1gCapabilityOptions(staType = S1gStaType.SENSOR), Cap.STA_TYPE_SENSOR, Cap.STA_TYPE_NON_SENSOR))
    }

    @Test
    fun `driver options mask capability bits`() {
        val caps = ChipCapabilities.of(Cap.MHZ_2, Cap.SGI, Cap.TRAVELING_PILOT_ONE_STREAM, Cap.AMPDU, Cap.CAC, ampduMss = 3, maxAmpduExp = 2)
        val on = S1gCapabilities.build(caps)
        val off = S1gCapabilities.build(caps, S1gCapabilityOptions(enableSgiRc = false, enableTravPilot = false, enableAmpdu = false))
        assertTrue(on[0].toInt() and 0x3E != 0 && off[0].toInt() and 0x3E == 0)
        assertTrue(on[2].toInt() and 0xC0 != 0 && off[2].toInt() and 0xC0 == 0)
        assertTrue(on[5].toInt() and 0x08 != 0 && off[5].toInt() and 0x08 == 0)
        assertTrue(on[3].toInt() and 0xF8 != 0 && off[3].toInt() and 0xF8 == 0)
        assertEquals(0, on[5].toInt() and 0x01) // centralized authentication control stays off unless enabled
        assertEquals(1, S1gCapabilities.build(caps, S1gCapabilityOptions(cacEnabled = true))[5].toInt() and 0x01)
    }

    @Test
    fun `capability flags are read from the firmware response`() {
        val body = ByteArray(21)
        body[0] = 0x15 // flags word 0: bits 0, 2, 4 = 2MHZ, 8MHZ, SGI
        body[4] = 0x20 // word 1 bit 5 -> flag 37 NDP_BEAMFORMING_REPORT
        body[16] = 7; body[19] = 3; body[20] = 9
        val c = ChipCapabilities.parse(body)
        assertTrue(c.supports(Cap.MHZ_2) && c.supports(Cap.MHZ_8) && c.supports(Cap.SGI) && !c.supports(Cap.MHZ_4))
        assertTrue(c.supports(Cap.NDP_BEAMFORMING_REPORT))
        assertEquals(7, c.ampduMss); assertEquals(3, c.maximumAmpduLengthExponent); assertEquals(9, c.mmssOffset)
        assertFailsWith<IllegalArgumentException> { ChipCapabilities.parse(ByteArray(20)) }
    }
}
