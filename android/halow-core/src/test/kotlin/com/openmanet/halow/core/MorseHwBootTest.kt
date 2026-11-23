// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.chip.BcfImage
import com.openmanet.halow.core.chip.FakeClock
import com.openmanet.halow.core.chip.FirmwareImage
import com.openmanet.halow.core.chip.HostTable
import com.openmanet.halow.core.chip.Mm81xx
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.chip.MorseHwException
import com.openmanet.halow.core.fake.FakeMm8108
import com.openmanet.halow.core.fake.FakeMorseDevice
import com.openmanet.halow.core.fake.FakeMorseDevice.Tx
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.usb.MorseUsbCommand
import com.openmanet.halow.core.usb.MorseUsbException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** End-to-end boot of the real [MorseHw] code against [FakeMm8108]. */
class MorseHwBootTest {

    private class Rig(chipId: Int = Mm81xx.MM8108B2_ID, config: MorseHw.Config = MorseHw.Config()) {
        val map = (EndpointMapper.map(FakeMorseDevice.observedInterface().endpoints) as EndpointMapResult.Ok).map
        val dev = FakeMorseDevice(map, chipId)
        val chip = FakeMm8108(dev, chipId)
        val bus = MorseBus(dev, map)
        val clock = FakeClock()
        val log = ArrayList<String>()
        val hw = MorseHw(bus, clock, config) { log += it }
    }

    private val fwBytes = TestElf.firmware(entry = 0x00100400, bcfAddr = 0x00200000, bcfSize = 256, manifest = 0x00118000)
    private fun fw() = FirmwareImage.parse(fwBytes)
    private fun bcf() = BcfImage.parse(TestElf.bcf())

    @Test
    fun `cold boot succeeds and reports everything`() {
        val r = Rig()
        val rep = r.hw.boot(fw(), bcf())

        assertEquals("MM8108B2", rep.chip.hwVersion)
        assertEquals(1, rep.tries)
        assertEquals(2, rep.segments)
        assertEquals(1004 + 300, rep.firmwareBytesWritten)
        assertEquals(72 + 36, rep.bcfBytesWritten)
        assertNull(rep.bcfError)
        assertEquals(HostTable.SemVer(57, 20, 0), rep.firmwareVersion)
        assertEquals(255, rep.bootCode)
        assertFalse(rep.failsafe)
        assertEquals("0c:bf:74:11:22:33", rep.extended.macString)
        assertEquals(MorseHw.State.ON, r.hw.state)
        assertTrue(rep.warnings.isEmpty(), rep.warnings.toString())
    }

    @Test
    fun `the chip sees reset, segments, manifest ptr, boot address, BCF and the MSI trigger`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())

        assertEquals(1, r.dev.resetCount)
        assertEquals(0x00100400, r.chip.bootAddress)
        assertEquals(0x00118000, r.chip.securityManifestPtr)
        assertEquals(1, r.chip.bootAttempts)

        val writes = r.chip.bulkWrites.associate { it.first to it.second }
        assertEquals(1004, writes[0x00100000]?.size)
        assertEquals(300, writes[0x00120000]?.size)
        assertEquals(108, writes[0x00200000]?.size) // BCF lands at the .fw_info address
    }

    @Test
    fun `the reset command precedes the first firmware write and the MSI is last`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        val cmds = r.dev.transactions.filterIsInstance<Tx.Command>().map { it.cmd }
        val resetIdx = cmds.indexOfFirst { it.dir == MorseUsbCommand.DIR_RESET }
        val firstSeg = cmds.indexOfFirst { it.dir == MorseUsbCommand.DIR_WRITE && it.address == 0x00100000 }
        val msi = cmds.indexOfFirst { it.dir == MorseUsbCommand.DIR_WRITE && it.address == MorseHw.MSI_ADDR }
        val bcfIdx = cmds.indexOfFirst { it.dir == MorseUsbCommand.DIR_WRITE && it.address == 0x00200000 }
        assertTrue(resetIdx in 0 until firstSeg, "reset $resetIdx before segments $firstSeg")
        assertTrue(bcfIdx in (firstSeg + 1) until msi, "BCF $bcfIdx between segments and MSI $msi")
    }

    @Test
    fun `reset waits the 400 ms settle and the boot trigger waits 60 ms`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        assertTrue(r.clock.totalSleptMs >= 400 + 60, "slept ${r.clock.totalSleptMs}")
    }

    @Test
    fun `post-boot restricted memory is reachable through request_mem_access`() {
        val r = Rig()
        r.chip.restrictAfterBoot = true
        r.hw.boot(fw(), bcf())
        assertTrue(r.chip.restricted)
        assertTrue(r.chip.violations.isEmpty(), r.chip.violations.toString())
        assertTrue(r.chip.memRequests.isNotEmpty(), "the extended host table lives outside the fixed regions")
        // and a later access also works
        assertEquals(HostTable.MAGIC, r.hw.reg32Read(r.hw.hostTablePtr))
        assertTrue(r.chip.violations.isEmpty())
    }

    @Test
    fun `without the restriction port the same boot would violate access rules`() {
        // Sanity check that the fake actually enforces: bypass MorseHw and read raw while restricted.
        val r = Rig()
        r.hw.boot(fw(), bcf())
        r.bus.reg32Read(0x00100500)
        assertTrue(r.chip.violations.isNotEmpty())
    }

    @Test
    fun `slow firmware boot is polled until the host table pointer appears`() {
        val r = Rig()
        r.chip.hostTablePtrDelayPolls = 20
        val rep = r.hw.boot(fw(), bcf())
        assertEquals(1, rep.tries)
        assertTrue(rep.bootMs in 95..120, "bootMs=${rep.bootMs}") // 20 polls x 5 ms
    }

    @Test
    fun `boot that exceeds 550 ms is retried and gives up after 3 tries`() {
        val r = Rig()
        r.chip.hostTablePtrDelayPolls = 1000
        val e = assertFailsWith<MorseHwException> { r.hw.boot(fw(), bcf()) }
        assertTrue("3 tries" in e.message!!, e.message)
        assertEquals(3, r.chip.bootAttempts)
        assertEquals(3, r.dev.resetCount) // a digital reset before every try
    }

    @Test
    fun `transient boot failure is recovered by the retry loop`() {
        val r = Rig()
        r.chip.failBootAttempts = 1
        val rep = r.hw.boot(fw(), bcf())
        assertEquals(2, rep.tries)
        assertEquals(2, r.dev.resetCount)
    }

    @Test
    fun `wrong magic fails`() {
        val r = Rig()
        r.chip.magic = 0x12345678
        assertFailsWith<MorseHwException> { r.hw.boot(fw(), bcf()) }
    }

    @Test
    fun `incompatible command ABI major is fatal`() {
        val r = Rig()
        r.chip.fwSemverMajor = 56
        val e = assertFailsWith<MorseHwException> { r.hw.boot(fw(), bcf()) }
        assertTrue("incompatible" in e.message!!)
    }

    @Test
    fun `different minor only warns`() {
        val r = Rig()
        r.chip.fwSemverMinor = 19
        val rep = r.hw.boot(fw(), bcf())
        assertEquals(1, rep.warnings.size)
        assertTrue("mismatch" in rep.warnings[0])
    }

    @Test
    fun `missing BCF still boots and is reported`() {
        val r = Rig()
        val rep = r.hw.boot(fw(), null)
        assertNull(rep.bcfBytesWritten)
        assertNotNull(rep.bcfError)
    }

    @Test
    fun `BCF without the configured country is non-fatal`() {
        val r = Rig()
        val rep = r.hw.boot(fw(), BcfImage.parse(TestElf.bcf(listOf("AU"))))
        assertNull(rep.bcfBytesWritten)
        assertTrue("US" in rep.bcfError!!)
        assertEquals(MorseHw.State.ON, r.hw.state)
    }

    @Test
    fun `firmware that omits the BCF address does not get a BCF written to address zero`() {
        val r = Rig()
        val noBcfAddr = FirmwareImage.parse(TestElf.build(0x100400, segs = listOf(TestElf.Seg(0x100000, ByteArray(64)))))
        val rep = r.hw.boot(noBcfAddr, bcf())
        assertNull(rep.bcfBytesWritten)
        assertTrue(r.chip.bulkWrites.none { it.first == 0 })
    }

    @Test
    fun `failsafe firmware is flagged with the boot code reason`() {
        val r = Rig()
        r.chip.firmwareFlags = HostTable.FW_FLAG_SUPPORT_S1G or HostTable.FW_FLAG_FAILSAFE_MODE
        r.chip.bootCode = 2
        val rep = r.hw.boot(fw(), bcf())
        assertTrue(rep.failsafe)
        assertTrue(rep.warnings.any { "FAILSAFE" in it && "BCF not found" in it }, rep.warnings.toString())
    }

    @Test
    fun `OTP board type and country are read before the reset`() {
        val r = Rig()
        r.chip.otpBoardType = 0x0808
        val rep = r.hw.boot(fw(), bcf())
        assertEquals(0x0808, rep.otpBoardType)
        assertNull(rep.otpCountry)
        assertEquals("US", rep.countryUsed)
        assertEquals("bcf_boardtype_0808.bin", MorseHw.bcfNameForBoardType(rep.otpBoardType))
        assertFalse(r.chip.otpPowered, "OTP is powered back down")
    }

    @Test
    fun `OTP encoded country overrides the configured one and limits regdom search`() {
        val r = Rig()
        r.chip.otpCountryWord = ('A'.code or ('U'.code shl 8)) // "AU"
        val rep = r.hw.boot(fw(), BcfImage.parse(TestElf.bcf(listOf("AU", "US"))))
        assertEquals("AU", rep.otpCountry)
        assertEquals("AU", rep.countryUsed)
        val bcfWrite = r.chip.bulkWrites.first { it.first == 0x00200000 }.second
        assertTrue(bcfWrite.copyOfRange(72, 72 + 33).all { it == 0x10.toByte() }) // AU regdom, not US
    }

    @Test
    fun `non printable OTP country is ignored`() {
        val r = Rig()
        r.chip.otpCountryWord = 0x0102
        assertNull(r.hw.boot(fw(), bcf()).otpCountry)
    }

    @Test
    fun `board type helper only names plausible ids`() {
        assertNull(MorseHw.bcfNameForBoardType(0))
        assertNull(MorseHw.bcfNameForBoardType(0xFFFE))
        assertNull(MorseHw.bcfNameForBoardType(null))
        assertEquals("bcf_boardtype_0a01.bin", MorseHw.bcfNameForBoardType(0x0a01))
    }

    @Test
    fun `unsupported chip id is rejected before anything is written`() {
        val r = Rig()
        r.dev.setChipId(0x0909)
        assertFailsWith<MorseHwException> { r.hw.boot(fw(), bcf()) }
        assertEquals(0, r.dev.resetCount)
        assertTrue(r.chip.bulkWrites.isEmpty())
    }

    @Test
    fun `detach mid boot propagates as Detached and is not retried`() {
        val r = Rig()
        // yank the cable as soon as the first firmware segment lands (after the reset)
        r.dev.writeHook = { addr, _ -> if (addr == 0x00100000) r.bus.markDetached() }
        assertFailsWith<MorseUsbException.Detached> { r.hw.boot(fw(), bcf()) }
        assertEquals(1, r.dev.resetCount) // not retried: a retry would reset again
    }

    @Test
    fun `chip without an extended host table fails clearly`() {
        val r = Rig()
        r.chip.includeExtendedTable = false
        val e = assertFailsWith<MorseHwException> { r.hw.boot(fw(), bcf()) }
        assertTrue("extended host table" in e.message!!)
    }

    // --- IRQs & health --------------------------------------------------------------------------

    @Test
    fun `irq handle counts reads status then clears it`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        r.chip.raiseIrq(0b101)
        assertEquals(0b101, r.hw.irqHandle())
        assertEquals(0, r.hw.irqHandle())
        assertEquals(1L, r.hw.irqStats.perBit[0]); assertEquals(1L, r.hw.irqStats.perBit[2])
        assertEquals(1L, r.hw.irqStats.nonZero)
        assertEquals(2L, r.hw.irqStats.handled)
    }

    @Test
    fun `stop notification irq fires the callback`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        var stopped = 0
        r.hw.onHwStop = { stopped++ }
        r.chip.raiseIrq(1 shl MorseHw.IRQ_HW_STOP_NOTIFICATION)
        r.hw.irqHandle()
        assertEquals(1, stopped)
    }

    @Test
    fun `enabling stop notification toggles only that INT1 enable bit`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        // boot already enabled the two YAPS interrupts (bits 0 and 1)
        val base = r.hw.reg32Read(MorseHw.INT1_EN)
        assertEquals(0x3, base and 0x3)
        r.hw.enableStopNotifications(true)
        assertEquals(base or (1 shl 27), r.hw.reg32Read(MorseHw.INT1_EN))
        r.hw.enableStopNotifications(false)
        assertEquals(base, r.hw.reg32Read(MorseHw.INT1_EN))
    }

    @Test
    fun `health check passes on a healthy chip and flags a lost host table`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        assertNull(r.hw.healthCheck())
        // firmware crashed: host table memory is trashed
        r.chip.magic = 0
        r.dev.poke32(r.chip.hostTableAddr, 0)
        // restricted chip: magic read must go through the granted window
        val msg = assertNotNull(r.hw.healthCheck())
        assertTrue("magic" in msg)
    }

    @Test
    fun `a run of failing IRQ passes is treated as a sudden disconnect and stops bus traffic`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        r.dev.failNextTransfers = 1000 // every transfer times out, as when the cable has just been pulled

        repeat(MorseHw.IRQ_FAILURES_BEFORE_DETACH) {
            assertFailsWith<MorseUsbException.TransferFailed> { r.hw.irqPump() }
        }
        assertFalse(r.bus.isAttached)
        assertEquals(MorseHw.State.STOPPED, r.hw.state)

        // Further passes fail fast with Detached and generate no USB transfers at all.
        val before = r.dev.transactions.size
        repeat(50) { assertFailsWith<MorseUsbException.Detached> { r.hw.irqPump() } }
        assertEquals(before, r.dev.transactions.size)
    }

    @Test
    fun `isolated IRQ failures do not trip the disconnect rule`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        repeat(10) {
            r.dev.failNextTransfers = 1
            assertFailsWith<MorseUsbException.TransferFailed> { r.hw.irqPump() }
            r.hw.irqPump() // a good pass in between resets the counter
        }
        assertTrue(r.bus.isAttached)
        assertEquals(MorseHw.State.ON, r.hw.state)
    }

    @Test
    fun `health check reports a bus failure instead of throwing`() {
        val r = Rig()
        r.hw.boot(fw(), bcf())
        r.dev.failNextTransfers = 1
        assertNotNull(r.hw.healthCheck())
    }

    @Test
    fun `fresh read of memory returns firmware segment bytes`() {
        val r = Rig(config = MorseHw.Config(enableOtpCheck = false))
        r.chip.restrictAfterBoot = false
        r.hw.boot(fw(), bcf())
        assertContentEquals(ByteArray(8) { (it % 251).toByte() }, r.hw.dmRead(0x00100000, 8))
    }
}
