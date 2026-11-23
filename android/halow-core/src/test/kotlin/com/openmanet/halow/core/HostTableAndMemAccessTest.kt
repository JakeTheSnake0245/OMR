// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.chip.ExtendedHostTable
import com.openmanet.halow.core.chip.FakeClock
import com.openmanet.halow.core.chip.HostTable
import com.openmanet.halow.core.chip.MemAccess
import com.openmanet.halow.core.chip.MemAccessException
import com.openmanet.halow.core.fake.FakeMm8108
import com.openmanet.halow.core.fake.FakeMorseDevice
import com.openmanet.halow.core.fake.FakeMorseDevice.Tx
import com.openmanet.halow.core.usb.EndpointMap
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.usb.MorseUsbCommand
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostTableTest {

    @Test
    fun `semver packs major 10 bits minor 12 bits patch 10 bits`() {
        val v = HostTable.semver((57 shl 22) or (20 shl 10) or 3)
        assertEquals(HostTable.SemVer(57, 20, 3), v)
        assertEquals("57.20.3", v.toString())
    }

    @Test
    fun `boot code strings`() {
        assertEquals("Boot completed successfully", HostTable.bootCodeToString(255))
        assertEquals("BCF not found", HostTable.bootCodeToString(2))
        assertEquals("Unknown boot code", HostTable.bootCodeToString(77))
    }

    @Test
    fun `flags are described by name`() {
        assertEquals("S1G|FAILSAFE", HostTable.describeFlags(HostTable.FW_FLAG_SUPPORT_S1G or HostTable.FW_FLAG_FAILSAFE_MODE))
        assertEquals("none", HostTable.describeFlags(0))
    }

    private fun parsedFromFake(): ExtendedHostTable {
        val map = (EndpointMapper.map(FakeMorseDevice.observedInterface().endpoints) as EndpointMapResult.Ok).map
        return ExtendedHostTable.parse(FakeMm8108(FakeMorseDevice(map)).buildExtendedTable())
    }

    @Test
    fun `extended host table TLVs are decoded`() {
        val t = parsedFromFake()
        assertEquals("0c:bf:74:11:22:33", t.macString)
        assertTrue(t.macIsSet)

        val c = assertNotNull(t.capabilities)
        assertContentEquals(intArrayOf(0x11, 0x22, 0x33, 0x44), c.flags)
        assertEquals(5, c.ampduMss); assertEquals(1, c.beamformeeStsCapability)
        assertEquals(2, c.numberSoundingDimensions); assertEquals(4, c.maximumAmpduLengthExponent); assertEquals(3, c.mmssOffset)

        assertEquals(0x00180000, t.bypassTxStatusAddr)
        assertEquals(0x00180100, t.bypassCmdRespAddr)
        assertEquals(true, t.insertSkbChecksum)
        assertEquals(8, t.maxApNumSta)
        assertEquals(255, t.bootCode)
        assertEquals(1, t.crashInfo.size)
        assertEquals(0x00190000, t.crashInfo[0].addr)
        assertEquals(0x400, t.crashInfo[0].len)
        assertEquals(36, assertNotNull(t.yapsTable).size)
        assertTrue(t.warnings.isEmpty(), t.warnings.toString())
    }

    private fun tlv(tag: Int, body: ByteArray, lenOverride: Int? = null): ByteArray {
        val len = lenOverride ?: (4 + body.size)
        return byteArrayOf(tag.toByte(), (tag shr 8).toByte(), len.toByte(), (len shr 8).toByte()) + body
    }

    private fun table(vararg tlvs: ByteArray, mac: ByteArray = ByteArray(6)): ByteArray {
        val body = tlvs.fold(ByteArray(0)) { a, b -> a + b }
        val out = ByteArray(10 + body.size)
        MorseUsbCommand.putLe32(out, 0, out.size)
        System.arraycopy(mac, 0, out, 4, 6)
        System.arraycopy(body, 0, out, 10, body.size)
        return out
    }

    @Test
    fun `all-zero mac is reported as unset`() {
        assertFalse(ExtendedHostTable.parse(table()).macIsSet)
    }

    @Test
    fun `zero length TLV stops the walk without looping forever`() {
        val t = ExtendedHostTable.parse(table(tlv(8, byteArrayOf(7)), tlv(0x55, ByteArray(0), lenOverride = 0), tlv(8, byteArrayOf(9))))
        assertEquals(7, t.bootCode) // second boot-code TLV is never reached
        assertTrue(t.warnings.any { "zero-length" in it })
    }

    @Test
    fun `truncated TLV is skipped with a warning`() {
        val t = ExtendedHostTable.parse(table(tlv(7, byteArrayOf(1, 0), lenOverride = 6))) // claims 6, needs 8 for max-sta
        assertNull(t.maxApNumSta)
        assertTrue(t.warnings.isNotEmpty())
    }

    @Test
    fun `table length larger than data read is clamped`() {
        val raw = table(tlv(8, byteArrayOf(0xFF.toByte())))
        MorseUsbCommand.putLe32(raw, 0, 100_000)
        val t = ExtendedHostTable.parse(raw)
        assertEquals(255, t.bootCode)
        assertTrue(t.warnings.any { "clamped" in it })
    }

    @Test
    fun `unknown tags are skipped`() {
        val t = ExtendedHostTable.parse(table(tlv(0x1234, byteArrayOf(1, 2, 3)), tlv(8, byteArrayOf(2))))
        assertEquals(2, t.bootCode)
    }
}

class MemAccessTest {
    private val map = (EndpointMapper.map(FakeMorseDevice.observedInterface().endpoints) as EndpointMapResult.Ok).map

    private class Rig(map: EndpointMap) {
        val dev = FakeMorseDevice(map)
        val chip = FakeMm8108(dev)
        val bus = MorseBus(dev, map)
        val clock = FakeClock()
        val ma = MemAccess(bus, clock).also { it.hwIsOn = true }
    }

    private fun Rig.cmds() = dev.transactions.filterIsInstance<Tx.Command>().map { it.cmd }

    @Test
    fun `unrestricted chip needs no request, just the state probe`() {
        val r = Rig(map)
        r.ma.request(0x00100000, 64)
        // exactly one READ of the state register (0x3c44) and nothing else
        assertEquals(listOf(MorseUsbCommand.read(MemAccess.REG_STATE, 4)), r.cmds())
        assertTrue(r.chip.memRequests.isEmpty())
    }

    @Test
    fun `restricted state is cached while HW is on`() {
        val r = Rig(map)
        r.chip.enterRestrictedState()
        r.ma.request(0x00100000, 64)
        r.dev.transactions.clear()
        assertTrue(r.ma.isRestrictionEnforced()) // cached: no bus traffic
        assertTrue(r.dev.transactions.isEmpty())
    }

    @Test
    fun `restricted access is requested then granted and cached`() {
        val r = Rig(map)
        r.chip.enterRestrictedState()

        r.ma.request(0x00100000, 64)
        assertEquals(listOf(0x00100000L to 64L), r.chip.memRequests)

        // second access inside the granted window: no new request
        r.ma.request(0x00100010, 16)
        assertEquals(1, r.chip.memRequests.size)

        // outside the window: new request
        r.ma.request(0x00200000, 8)
        assertEquals(2, r.chip.memRequests.size)
    }

    @Test
    fun `request handshake writes status addr size then triggers`() {
        val r = Rig(map)
        r.chip.enterRestrictedState()
        r.dev.transactions.clear()
        r.ma.request(0x00100000, 64)
        val writes = r.dev.transactions.filterIsInstance<Tx.Command>().map { it.cmd }.filter { it.dir == MorseUsbCommand.DIR_WRITE }
        assertEquals(
            listOf(MemAccess.REG_STATUS, MemAccess.REG_ADDR, MemAccess.REG_SIZE, MemAccess.REG_TRGR2_SET),
            writes.map { it.address },
        )
    }

    @Test
    fun `fixed regions never need a request`() {
        val r = Rig(map)
        r.chip.enterRestrictedState()
        r.ma.request(0x3c50, 4) // INT1 status (hostsync)
        r.ma.request(0x20AC, 4) // reset register
        assertTrue(r.chip.memRequests.isEmpty())
    }

    @Test
    fun `writing the reset register clears the enforced flag`() {
        val r = Rig(map)
        r.chip.enterRestrictedState()
        r.ma.request(0x00100000, 4)
        assertTrue(r.ma.isEnforcedCached)
        r.ma.request(0x20AC, 4)
        assertFalse(r.ma.isEnforcedCached)
    }

    @Test
    fun `expandable region requests the whole window`() {
        val r = Rig(map)
        r.chip.enterRestrictedState()
        r.ma.request(0x00170100, 32)
        assertEquals(listOf(0x00170000L to (0x00180000L - 64 - 0x00170000L)), r.chip.memRequests)
        r.ma.request(0x00170200, 32) // now cached
        assertEquals(1, r.chip.memRequests.size)
    }

    @Test
    fun `denied request throws`() {
        val r = Rig(map)
        r.chip.enterRestrictedState(); r.chip.denyMemRequests = true
        assertFailsWith<MemAccessException> { r.ma.request(0x00100000, 4) }
    }

    @Test
    fun `unanswered request times out after about 5 ms`() {
        val r = Rig(map)
        r.chip.enterRestrictedState(); r.chip.ignoreMemRequests = true
        assertFailsWith<MemAccessException> { r.ma.request(0x00100000, 4) }
        assertTrue(r.clock.totalSleptMs in 4..8, "slept ${r.clock.totalSleptMs} ms")
    }

    @Test
    fun `override state disables enforcement for good`() {
        val r = Rig(map)
        r.chip.setStateRegister(MemAccess.STATE_OVERRIDDEN)
        assertFalse(r.ma.isRestrictionEnforced())
        r.dev.transactions.clear()
        r.chip.setStateRegister(MemAccess.STATE_RESTRICTED) // ignored once overridden
        r.ma.request(0x00100000, 4)
        assertTrue(r.dev.transactions.isEmpty())
    }

    @Test
    fun `region maths matches mem_access_is_within_region`() {
        assertTrue(MemAccess.withinRegion(0x100, 16, 0x100, 0x110))
        assertFalse(MemAccess.withinRegion(0x100, 17, 0x100, 0x110))   // spills past end
        assertFalse(MemAccess.withinRegion(0x0FF, 1, 0x100, 0x110))    // before start
        assertFalse(MemAccess.withinRegion(0x110, 0, 0x100, 0x110))    // start == end is outside
        assertFalse(MemAccess.withinRegion(-16, 32, 0, 0xFFFFFFFFL))   // address + len wraps u32
    }
}
