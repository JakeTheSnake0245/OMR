// SPDX-License-Identifier: GPL-2.0-or-later
//
// The "struct morse" subset needed to reset, load and boot an MM81xx over USB — morse_driver tag
// mm8108-2.2.3. See docs/P1-design.md for the full function-by-function mapping:
//   bus.h:49-90 wrappers · hw.c:60-230, :477, :879-910 · firmware.c:176-318, :701-848, :1255-1546
//   mm81xx.c:363-460, :613-735, :752-797, :871-890
package com.openmanet.halow.core.chip

import com.openmanet.halow.core.hostif.CommandChannel
import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.usb.MorseUsbCommand
import com.openmanet.halow.core.usb.MorseUsbException
import com.openmanet.halow.core.yaps.YapsEngine
import com.openmanet.halow.core.yaps.YapsTable

class MorseHwException(message: String, cause: Throwable? = null) : Exception(message, cause)

class MorseHw(
    val bus: MorseBus,
    private val clock: Clock = Clock.System,
    val config: Config = Config(),
    private val log: (String) -> Unit = {},
) {
    data class Config(
        /** `mors->country` (mac.c:203). The brief asks for US; upstream's Kconfig default is AU. */
        val country: String = "US",
        /** `enable_otp_check`, init.c:33 */
        val enableOtpCheck: Boolean = true,
        /** CONFIG_MORSE_SDIO_RESET_TIME, Makefile:67 — slept after *every* digital reset, even on USB. */
        val resetSettleMs: Long = 400,
        /** MM81XX FIRMWARE_BOOT_TIMEOUT_MS, mm81xx.c:116 */
        val coldBootTimeoutMs: Long = 550,
        /** MEM_ACCESS_INITIAL_DELAY_MS, mm81xx.c:119 (×12 on FPGA) */
        val firmwareTriggerDelayMs: Long = 60,
        val maxInitTries: Int = 3,
    )

    enum class State { OFF, ON, STOPPED, RESTARTING }

    @Volatile
    var state: State = State.OFF
        private set

    val memAccess = MemAccess(bus, clock, log)

    var chipId: Int = 0
        private set
    var hostTablePtr: Int = 0
        private set
    var firmwareFlags: Int = 0
        private set

    /** Set once the OTP read says the country is fixed (MORSE_STATE_FLAG_REGDOM_SET_BY_OTP). */
    var regdomSetByOtp = false
        private set
    var country: String = config.country
        private set
    var boardId: Int? = null
        private set
    var extendedHostTable: ExtendedHostTable? = null
        private set

    /** The YAPS chip interface and the command channel on top of it — present once the firmware has booted. */
    var yaps: YapsEngine? = null
        private set
    var commands: CommandChannel? = null
        private set

    /** Chip-to-host stop notification (IRQ bit 27) — the firmware is telling us it halted. */
    @Volatile
    var onHwStop: (() -> Unit)? = null

    /**
     * Beacon interrupt for a vif (INT1 bit 17 + vif id, hw.h:97-98): the firmware wants the next beacon for a
     * mesh/AP interface (morse_beacon_irq_handle, beacon.c:538). Called from the interrupt pump thread.
     */
    @Volatile
    var onBeaconIrq: ((vifId: Int) -> Unit)? = null
    @Volatile
    private var beaconIrqsEnabled = 0 // bit i = vif i

    /** morse_beacon_irq_enable() (beacon.c:560). */
    fun beaconIrqEnable(vifId: Int, enable: Boolean) {
        require(vifId in 0 until BEACON_IRQ_COUNT) { "bad vif id $vifId" }
        irqEnable(BEACON_IRQ_BASE + vifId, enable)
        beaconIrqsEnabled = if (enable) beaconIrqsEnabled or (1 shl vifId) else beaconIrqsEnabled and (1 shl vifId).inv()
    }

    private var chipWasReset = false

    fun setState(s: State) {
        state = s
        memAccess.hwIsOn = s == State.ON
    }

    // --- bus.h:49-90 wrappers: request memory access, then do the raw transfer -----------------

    fun reg32Read(addr: Int): Int = wrap { memAccess.request(addr, 4); bus.reg32Read(addr) }
    fun reg32Write(addr: Int, v: Int) = wrap { memAccess.request(addr, 4); bus.reg32Write(addr, v) }
    fun dmRead(addr: Int, len: Int): ByteArray = wrap { memAccess.request(addr, len); bus.memRead(addr, len) }
    fun dmWrite(addr: Int, data: ByteArray) = wrap { memAccess.request(addr, data.size); bus.memWrite(addr, data) }

    private inline fun <T> wrap(block: () -> T): T = try {
        block()
    } catch (e: MemAccessException) {
        throw MorseHwException(e.message ?: "memory access failed", e)
    }

    // --- hw.c: chip validation ------------------------------------------------------------------

    /**
     * morse_chip_cfg_set_and_validate(), hw.c:438-460. Goes through the bus.h wrapper (hw.c:447 uses
     * `morse_reg32_read`), so a chip that is already running firmware with restricted memory access
     * (e.g. app restarted without a replug) still answers correctly.
     */
    fun validateChip(): DecodedChipId {
        val id = Mm81xx.decode(reg32Read(Mm81xx.REG_CHIP_ID))
        if (!id.accepted) throw MorseHwException("chip ID ${id.describe()}")
        chipId = id.raw
        return id
    }

    // --- hw.c:199 / :884, mm81xx.c:613-735 -----------------------------------------------------

    fun toggleAonLatch() {
        val address = AON_LATCH_ADDR
        val mask = AON_LATCH_MASK
        val latch = reg32Read(address)
        reg32Write(address, latch and mask.inv())
        clock.sleepMs(5)
        reg32Write(address, latch or mask)
        clock.sleepMs(5)
        reg32Write(address, latch and mask.inv())
        clock.sleepMs(5)
    }

    /** morse_hw_clear_aon(): skipped while restricted (hw.c:891). USB keeps its power domain via aon[0]=0x8. */
    fun clearAon() {
        if (memAccess.isRestrictionEnforced()) {
            log("memory access restriction enabled; clear_aon not permitted")
            return
        }
        for (idx in 0 until AON_COUNT) {
            reg32Write(AON_ADDR + 4 * idx, if (idx == 0) AON_RESET_USB_VALUE else 0)
        }
        toggleAonLatch()
    }

    private fun enableInternalSlowClock() {
        if (memAccess.isRestrictionEnforced()) return // "handled by the chip when restriction is enforced"
        log("enabling internal slow clock")
        val v = reg32Read(RC_CLK_POWER_OFF_ADDR) and RC_CLK_POWER_OFF_MASK.inv()
        reg32Write(RC_CLK_POWER_OFF_ADDR, v)
        toggleAonLatch()
        clock.sleepMs(SLOW_RC_POWER_ON_DELAY_MS)
    }

    private fun disablePmuCtrlCpu() {
        if (memAccess.isRestrictionEnforced()) return
        log("disabling PMU control to CPU")
        val v = reg32Read(AON_PMU_CTRL_ADDR) and AON_PMU_CTRL_MASK.inv()
        reg32Write(AON_PMU_CTRL_ADDR, v)
        toggleAonLatch()
    }

    /** mm81xx_digital_reset(), mm81xx.c:688-735, USB branch. */
    fun digitalReset() {
        enableInternalSlowClock() // "This should be the first step in digital reset, do not reorder"
        disablePmuCtrlCpu()
        bus.ndrReset() // morse_usb_ndr_reset(): USB RESET command
        clock.sleepMs(config.resetSettleMs)
        chipWasReset = true
        // After a reset nothing the firmware told us about memory access is valid any more.
        memAccess.resetCache()
    }

    // --- OTP (mm81xx.c:363-460, :752-797) -------------------------------------------------------

    private fun otpPowerUp() {
        reg32Write(OTP_PENVDD2, 1); reg32Write(OTP_PLDO, 1); reg32Write(OTP_PDSTB, 1)
    }

    private fun otpPowerDown() {
        reg32Write(OTP_PDSTB, 0); reg32Write(OTP_PLDO, 0); reg32Write(OTP_PENVDD2, 0)
    }

    private fun otpReadEnable() { reg32Write(OTP_PTM, 0); reg32Write(OTP_PCE, 1) }
    private fun otpReadDisable() { reg32Write(OTP_PCE, 0) }

    /** mm81xx_otp_read(), mm81xx.c:404-432, including its off-by-one when the read completes on try 5. */
    private fun otpRead(bank: Int, ignoreEcc: Int): Int {
        reg32Write(OTP_PA, bank)
        reg32Write(OTP_PECCRDB, ignoreEcc)
        val tmp = reg32Read(OTP_AUTO_RD_START) and 1.inv()
        reg32Write(OTP_AUTO_RD_START, 1 or tmp)
        var autoRd = 1
        var i = 0
        while (i < 5 && autoRd != 0) {
            clock.sleepMs(0)
            autoRd = reg32Read(OTP_AUTO_RD_START) and 1
            i++
        }
        if (i == 5) throw MorseHwException("OTP read of bank $bank timed out (EIO)")
        return reg32Read(OTP_PDOUT)
    }

    private fun otpWord(bank: Int, cachedAddr: Int): Int =
        if (memAccess.isRestrictionEnforced()) {
            reg32Read(cachedAddr) // chip has already cached the OTP config in RAM
        } else {
            otpPowerUp(); otpReadEnable()
            try { otpRead(bank, 1) } finally { otpReadDisable(); otpPowerDown() }
        }

    /** mm81xx_get_board_type(), mm81xx.c:434. */
    fun readBoardType(): Int = otpWord(OTP_BOARD_TYPE_BANK, OTP_CONFIG_BOARD_TYPE_ADDR) and 0xFFFF

    /** mm81xx_read_encoded_country(), mm81xx.c:752. Null = "not set"/unusable (-ENOENT). */
    fun readEncodedCountry(): String? {
        val w = otpWord(OTP_COUNTRY_BANK, OTP_CONFIG_COUNTRY_ADDR) and 0xFFFF
        if (w == 0) return null
        val c0 = w and 0xFF
        val c1 = w ushr 8
        if (c0 < 0x20 || c1 < 0x20 || c0 > 0x7E || c1 > 0x7E) {
            log("ignoring OTP country code 0x%02X%02X (out of range)".format(c0, c1))
            return null
        }
        return "" + c0.toChar() + c1.toChar()
    }

    // --- firmware.c ------------------------------------------------------------------------------

    private fun invalidateHostPtr() { // firmware.c:801
        hostTablePtr = 0
        reg32Write(MANIFEST_PTR_ADDR, 0)
    }

    /** morse_set_boot_addr(), firmware.c:176: skipped if restricted. */
    private fun setBootAddr(addr: Int) {
        log("overwriting boot address to 0x%x".format(addr))
        if (memAccess.isRestrictionEnforced()) return
        reg32Write(BOOT_ADDR_REG, addr)
    }

    /** morse_firmware_load(), firmware.c:232-318. Returns total bytes written. */
    fun firmwareLoad(fw: FirmwareImage): Int {
        var total = 0
        for (seg in fw.segments()) {
            // NB upstream swallows a failed segment write (firmware.c:293-314 overwrites `ret`); we abort.
            dmWrite(seg.address, seg.data)
            total += seg.data.size
        }
        fw.securityManifestAddr?.let { reg32Write(SECURITY_MANIFEST_PTR_ADDR, it) }
        if (fw.entry != 0) setBootAddr(fw.entry)
        return total
    }

    /** morse_bcf_load()'s write step. Returns bytes written. */
    fun bcfLoad(bcf: BcfImage, fw: FirmwareImage): Int {
        if (fw.bcfAddress == 0) throw MorseHwException("firmware did not provide a BCF address (.fw_info TLV 1)")
        val sel = bcf.select(country, regdomSetByOtp, fw.bcfSize)
        dmWrite(fw.bcfAddress, sel.bytes)
        log("BCF written: ${sel.bytes.size} bytes @0x%08X, regdoms=${sel.regdoms}".format(fw.bcfAddress) +
            (sel.usedFallback?.let { " (fallback $it for $country)" } ?: ""))
        return sel.bytes.size
    }

    /** morse_firmware_trigger(), firmware.c:701. */
    private fun firmwareTrigger() {
        clearAon()
        reg32Write(MSI_ADDR, MSI_HOST_INT)
        memAccess.resetCache()
        val mult = if (Mm81xxFpga.isFpga(chipId)) 12 else 1
        clock.sleepMs(config.firmwareTriggerDelayMs * mult)
    }

    /** morse_firmware_get_host_table_ptr(), firmware.c:812. */
    fun waitHostTablePtr(): Long {
        val start = clock.nowMs()
        val deadline = start + config.coldBootTimeoutMs
        while (true) {
            try {
                hostTablePtr = reg32Read(MANIFEST_PTR_ADDR)
            } catch (e: MorseUsbException) {
                if (e is MorseUsbException.Detached) throw e // upstream ignores other errors and keeps polling
            } catch (_: MorseHwException) {
            }
            if (hostTablePtr != 0) break
            if (clock.nowMs() > deadline) throw MorseHwException("FW manifest pointer not set after ${config.coldBootTimeoutMs} ms (EIO)")
            clock.sleepMs(5)
        }
        val took = clock.nowMs() - start
        log("HW booted in $took ms")
        return took
    }

    /** morse_firmware_magic_verify(), firmware.c:726. */
    fun magicVerify() {
        val magic = try {
            reg32Read(hostTablePtr + HostTable.OFF_MAGIC)
        } catch (e: MorseUsbException) {
            if (e is MorseUsbException.Detached) throw e
            HostTable.MAGIC.inv() // upstream pre-loads "not the magic value" and ignores the read error
        }
        if (magic != HostTable.MAGIC) {
            throw MorseHwException("FW magic mismatch 0x%08x:0x%08x (EIO)".format(HostTable.MAGIC, magic))
        }
    }

    /** morse_firmware_get_fw_flags(), firmware.c:746. */
    fun readFirmwareFlags(): Int {
        firmwareFlags = reg32Read(hostTablePtr + HostTable.OFF_FIRMWARE_FLAGS)
        return firmwareFlags
    }

    fun readFirmwareVersion(): HostTable.SemVer =
        HostTable.semver(reg32Read(hostTablePtr + HostTable.OFF_FW_VERSION))

    /** morse_firmware_check_compatibility(), firmware.c:763. Returns warnings. */
    fun checkCompatibility(): List<String> {
        val v = readFirmwareVersion()
        if (v.major != HostTable.DRIVER_CMD_SEMVER_MAJOR) {
            throw MorseHwException(
                "incompatible FW version: (port) ${HostTable.DRIVER_CMD_SEMVER_MAJOR}.${HostTable.DRIVER_CMD_SEMVER_MINOR}." +
                    "${HostTable.DRIVER_CMD_SEMVER_PATCH}, (chip) $v (EPERM)",
            )
        }
        if (v.minor != HostTable.DRIVER_CMD_SEMVER_MINOR) {
            return listOf("FW version mismatch, some features might not be supported: (port) 57.20.0, (chip) $v")
        }
        return emptyList()
    }

    /** morse_firmware_parse_extended_host_table() + read_ext_host_table, firmware.c:850-910, :1089-1190. */
    fun parseExtendedHostTable(): ExtendedHostTable {
        readFirmwareFlags()
        val ptr = reg32Read(hostTablePtr + HostTable.OFF_EXT_HOST_TABLE_ADDR)
        if (ptr == 0) throw MorseHwException("firmware did not populate the extended host table (ENXIO)")
        val len = roundToWord(reg32Read(ptr))
        if (len <= 0 || len > MAX_EXT_TABLE) throw MorseHwException("implausible extended host table length $len (EINVAL)")
        val t = ExtendedHostTable.parse(dmRead(ptr, len))
        extendedHostTable = t
        t.warnings.forEach { log("WARN: ext host table: $it") }
        return t
    }

    // --- hw.c:60-170: interrupts -----------------------------------------------------------------

    class IrqStats {
        @Volatile var handled = 0L
        @Volatile var nonZero = 0L
        @Volatile var lastStatus = 0
        @Volatile var orAllStatus = 0
        val perBit = LongArray(32)
    }

    val irqStats = IrqStats()

    /** hw_enable_irq(), hw.c:60-77 (INT1 only; this port never uses IRQs >= 32). */
    fun irqEnable(irq: Int, enable: Boolean) {
        require(irq in 0..31)
        val mask = 1 shl irq
        var en = reg32Read(INT1_EN)
        en = if (enable) en or mask else en and mask.inv()
        reg32Write(INT1_CLR, mask)
        reg32Write(INT1_EN, en)
    }

    /** morse_hw_enable_stop_notifications(), hw.c:433. */
    fun enableStopNotifications(enable: Boolean) = irqEnable(IRQ_HW_STOP_NOTIFICATION, enable)

    /**
     * morse_hw_irq_handle(), hw.c:147-196. P1 has no chip_if (YAPS) so data/beacon IRQs are only counted
     * and then cleared. Returns the status read (0 = nothing pending).
     */
    fun irqHandle(): Int {
        val status = reg32Read(INT1_STS)
        irqStats.handled++
        if (status == 0) return 0
        irqStats.nonZero++
        irqStats.lastStatus = status
        irqStats.orAllStatus = irqStats.orAllStatus or status
        for (b in 0 until 32) if (status and (1 shl b) != 0) irqStats.perBit[b]++
        if (status and (1 shl IRQ_HW_STOP_NOTIFICATION) != 0) {
            log("ERROR: chip raised HW STOP notification (firmware halted)")
            // morse_hw_irq_handle schedules a coredump; its first line is the firmware's own stop string
            runCatching { readCrashInfo() }.getOrNull()?.let { log("firmware stop info: $it") }
            onHwStop?.invoke()
        }
        // Acknowledge first, then let the chip interface read: anything that arrives after the status
        // read raises the interrupt again instead of being lost (upstream queues work after the clear).
        reg32Write(INT1_CLR, status)
        if (status and CHIP_IF_IRQ_MASK != 0) yaps?.onIrq(status)
        // masked_status = (status & beacon_irqs_enabled) >> MORSE_INT_BEACON_BASE_NUM (beacon.c:538-556)
        val beacons = (status ushr BEACON_IRQ_BASE) and beaconIrqsEnabled
        if (beacons != 0) {
            val cb = onBeaconIrq
            if (cb != null) for (vif in 0 until BEACON_IRQ_COUNT) if (beacons and (1 shl vif) != 0) cb(vif)
        }
        return status
    }

    /**
     * The firmware's stop string, "<text>:<line> (hart:<n>)", from the crash-info regions its host table advertises
     * (get_crash_info, coredump.c:229). Each region is `{le32 hart, le32 line, char text[]}`. Null if none holds one.
     */
    fun readCrashInfo(): String? {
        for (loc in extendedHostTable?.crashInfo.orEmpty()) {
            if (loc.len < 9) continue
            val b = dmRead(loc.addr, loc.len)
            val hart = MorseUsbCommand.getLe32(b, 0)
            val line = MorseUsbCommand.getLe32(b, 4)
            var end = 8
            while (end < b.size && b[end] != 0.toByte()) end++
            val text = String(b, 8, end - 8, Charsets.ISO_8859_1)
            if (text.isNotEmpty() || line > 0) return "$text:$line (hart:$hart)"
        }
        return null
    }

    private var consecutiveIrqFailures = 0

    /**
     * The interrupt pump's entry point: [irqHandle] plus the sudden-disconnect rule of
     * morse_usb_int_handler (usb.c:162-181), which treats a run of failing URBs as the device having
     * vanished (EPROTO/EILSEQ/ETIME/EPIPE) — clears ATTACHED and stops the HW. Android only tells us
     * about unplug via a broadcast that can lag ~200 ms, during which the endpoint completes with errors
     * hundreds of times; after [IRQ_FAILURES_BEFORE_DETACH] consecutive failures we stop touching the bus.
     */
    fun irqPump(): Int =
        try {
            irqHandle().also { consecutiveIrqFailures = 0 }
        } catch (e: MorseUsbException.Detached) {
            throw e
        } catch (e: MorseUsbException) {
            if (++consecutiveIrqFailures == IRQ_FAILURES_BEFORE_DETACH) {
                log("USB sudden disconnect suspected: $consecutiveIrqFailures consecutive IRQ failures (${e.message})")
                bus.markDetached()
                setState(State.STOPPED)
            }
            throw e
        }

    /** morse_hw_irq_clear(), hw.c:179. */
    fun irqClearAll() {
        reg32Write(INT1_CLR, -1)
        reg32Write(INT2_CLR, -1)
    }

    // --- boot orchestration ------------------------------------------------------------------------

    class BootReport(
        val chip: DecodedChipId,
        val otpBoardType: Int?,
        val otpCountry: String?,
        val countryUsed: String,
        val tries: Int,
        val firmwareBytesWritten: Int,
        val segments: Int,
        val bcfBytesWritten: Int?,
        val bcfError: String?,
        val bootMs: Long,
        val firmwareVersion: HostTable.SemVer,
        val firmwareFlags: Int,
        val bootCode: Int?,
        val extended: ExtendedHostTable,
        val warnings: List<String>,
    ) {
        val failsafe: Boolean get() = firmwareFlags and HostTable.FW_FLAG_FAILSAFE_MODE != 0
    }

    /**
     * morse_firmware_prepare() + the tail of morse_usb_probe() (usb.c:874-911):
     * OTP checks → (reset) → up to 3 × {digital reset, invalidate ptr, load, BCF, trigger, wait ptr, magic}
     * → compatibility → state ON → extended host table. FullMAC vs softMAC is simply which image is passed.
     */
    fun boot(fw: FirmwareImage, bcf: BcfImage?, resetHw: Boolean = false): BootReport {
        val chip = validateChip()
        setState(State.OFF)

        // firmware.c:1480-1488
        var otpCountry: String? = null
        var otpBoard: Int? = null
        if (config.enableOtpCheck) {
            otpBoard = runCatching { readBoardType() }.getOrElse { if (it is MorseUsbException.Detached) throw it; null }
            boardId = otpBoard
            otpCountry = runCatching { readEncodedCountry() }.getOrElse { if (it is MorseUsbException.Detached) throw it; null }
            if (otpCountry != null) { regdomSetByOtp = true; country = otpCountry }
            log("OTP: board type=${otpBoard?.let { "0x%04x".format(it) } ?: "?"} country=${otpCountry ?: "not set"}")
        }

        if (resetHw) { // firmware.c:1520-1527 (pre_firmware_ndr hook is a no-op on USB)
            clearAon()
        }

        val warnings = ArrayList<String>()
        var tries = 0
        var segs = 0
        var written = 0
        var bcfBytes: Int? = null
        var bcfError: String? = null
        var bootMs = 0L
        var lastError: Exception? = null
        var ok = false
        while (tries < config.maxInitTries && !ok) {
            tries++
            try {
                // morse_firmware_init_try(), firmware.c:1255-1331
                if (chipWasReset) log("WARN: chip was already reset") else digitalReset()
                chipWasReset = false
                invalidateHostPtr()
                segs = fw.segments().size
                written = firmwareLoad(fw)
                bcfBytes = null; bcfError = null
                if (bcf != null) {
                    try { bcfBytes = bcfLoad(bcf, fw) } catch (e: Exception) {
                        if (e is MorseUsbException.Detached) throw e
                        bcfError = e.message ?: e.toString()
                        log("WARN: BCF load failed (${e.message}); firmware will start in failsafe mode")
                    }
                } else {
                    bcfError = "no BCF supplied"
                }
                firmwareTrigger()
                bootMs = waitHostTablePtr()
                magicVerify()
                ok = true
            } catch (e: MorseUsbException.Detached) {
                throw e
            } catch (e: Exception) {
                lastError = e
                log("boot try $tries/${config.maxInitTries} failed: ${e.message}")
            }
        }
        if (!ok) throw MorseHwException("firmware init failed after $tries tries: ${lastError?.message}", lastError)

        warnings += checkCompatibility()
        // morse_hw_headless_reset() is a no-op for us. usb.c:875-876:
        setState(State.ON)

        val ext = parseExtendedHostTable()
        startChipInterface(ext)
        val ver = readFirmwareVersion()
        val bootCode = ext.bootCode
        if (firmwareFlags and HostTable.FW_FLAG_FAILSAFE_MODE != 0) {
            warnings += "firmware is in FAILSAFE mode: ${HostTable.bootCodeToString(bootCode ?: 0)}" // firmware.c:1181
        }
        return BootReport(
            chip, otpBoard, otpCountry, country, tries, written, segs, bcfBytes, bcfError, bootMs,
            ver, firmwareFlags, bootCode, ext, warnings,
        )
    }

    /** Set up YAPS + the command channel from the extended host table (morse_yaps_hw_read_table, yaps_hw.c:224). */
    private fun startChipInterface(ext: ExtendedHostTable) {
        val raw = ext.yapsTable ?: run { log("firmware published no YAPS table; host interface unavailable"); return }
        val table = try { YapsTable.parse(raw) } catch (e: Exception) { log("bad YAPS table: ${e.message}"); return }
        log("YAPS ${table.describe()}")
        val engine = YapsEngine(this, table, ext.insertSkbChecksum == true, clock, log)
        val channel = CommandChannel(engine, clock, log)
        engine.sink = channel
        yaps?.stop()
        yaps = engine
        commands = channel
        engine.start()
    }

    /**
     * P1 stand-in for the watchdog's health check (watchdog.c:250-300 uses a firmware command, which needs
     * the P3 command channel). Reads chip ID, host-table magic and firmware flags.
     */
    fun healthCheck(): String? = try {
        val id = reg32Read(Mm81xx.REG_CHIP_ID) // wrapper, like watchdog.c:155
        when {
            id != chipId -> "chip ID changed: 0x%08X != 0x%08X".format(id, chipId)
            reg32Read(hostTablePtr + HostTable.OFF_MAGIC) != HostTable.MAGIC -> "host table magic lost"
            else -> {
                readFirmwareFlags() // failsafe, if any, was already reported by boot()
                commands?.healthCheck() // the real watchdog probe (watchdog.c:280): the firmware must answer
                null
            }
        }
    } catch (e: MorseUsbException.Detached) {
        throw e
    } catch (e: Exception) {
        "health check failed: ${e.message}"
    }

    companion object {
        // mm81xx.c:20-60 register map
        const val MANIFEST_PTR_ADDR = 0x00002d40
        const val SECURITY_MANIFEST_PTR_ADDR = 0x0011fffc
        const val BOOT_ADDR_REG = 0x00002084
        const val MSI_ADDR = 0x00004100
        const val MSI_HOST_INT = 0x1

        const val AON_ADDR = 0x00002114
        const val AON_COUNT = 2
        const val AON_RESET_USB_VALUE = 0x8
        const val AON_LATCH_ADDR = 0x00405020
        const val AON_LATCH_MASK = 0x1
        const val AON_PMU_CTRL_ADDR = 0x00405020
        const val AON_PMU_CTRL_MASK = 0x00000080
        const val RC_CLK_POWER_OFF_ADDR = 0x00405020
        const val RC_CLK_POWER_OFF_MASK = 0x00000040
        const val SLOW_RC_POWER_ON_DELAY_MS = 2L

        // OTP
        const val OTP_PLDO = 0x4014
        const val OTP_PENVDD2 = 0x4010
        const val OTP_PDSTB = 0x4018
        const val OTP_PTM = 0x401c
        const val OTP_PCE = 0x4020
        const val OTP_PA = 0x4034
        const val OTP_PECCRDB = 0x4048
        const val OTP_AUTO_RD_START = 0x400c
        const val OTP_PDOUT = 0x4040
        const val OTP_BOARD_TYPE_BANK = 26
        const val OTP_COUNTRY_BANK = 25
        private const val OTP_CONFIG_BASE = 0x2AC000 - 44
        const val OTP_CONFIG_COUNTRY_ADDR = OTP_CONFIG_BASE + 16
        const val OTP_CONFIG_BOARD_TYPE_ADDR = OTP_CONFIG_BASE + 20

        // hostsync: MM81XX_REG_INT_BASE 0x3c50, hw.h:40-47
        const val INT1_STS = 0x3c50
        const val INT1_CLR = 0x3c58
        const val INT1_EN = 0x3c5c
        const val INT2_CLR = 0x3c68
        const val IRQ_HW_STOP_NOTIFICATION = 27 // hw.h MORSE_INT_HW_STOP_NOTIFICATION_NUM

        /** YAPS interrupts: FC_PKT_WAITING (bit 0) and FC_PACKET_FREED_UP (bit 1). */
        private const val CHIP_IF_IRQ_MASK = 0x3

        /** Per-vif beacon interrupts: MORSE_INT_BEACON_VIF_MASK_ALL = GENMASK(24, 17) (hw.h:97-98). */
        const val BEACON_IRQ_BASE = 17
        const val BEACON_IRQ_COUNT = 8

        private const val MAX_EXT_TABLE = 64 * 1024

        /** Consecutive failing IRQ passes after which the device is presumed unplugged. */
        const val IRQ_FAILURES_BEFORE_DETACH = 3

        /** `bcf_boardtype_%04x.bin` selection rule, firmware.c:1422-1431 (serial "default"). */
        fun bcfNameForBoardType(id: Int?): String? =
            if (id != null && id > 0 && id < 0xFFFE) "bcf_boardtype_%04x.bin".format(id) else null
    }
}

internal object Mm81xxFpga {
    fun isFpga(chipId: Int) = ((chipId shr 12) and 0xF) == Mm81xx.CHIP_TYPE_FPGA
}
