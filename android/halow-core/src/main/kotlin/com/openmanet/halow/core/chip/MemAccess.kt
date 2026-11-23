// SPDX-License-Identifier: GPL-2.0-or-later
//
// Port of mem_access.c (whole file) — morse_driver tag mm8108-2.2.3, with the MM81xx configuration from
// mm81xx.c:~76-98 (fixed/expandable regions) and register offsets from hw.h:46-52, :30-38.
//
// Once firmware is running, the chip can report "restricted" and every access outside a few fixed
// regions must first be requested from the chip (status/addr/size registers + a trigger interrupt)
// and granted. mem_access_request() is invoked by the bus.h wrappers (morse_reg32_*/morse_dm_*).
package com.openmanet.halow.core.chip

import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.usb.MorseUsbException

class MemAccess(
    private val raw: MorseBus,
    private val clock: Clock,
    private val log: (String) -> Unit = {},
) {
    /** morse_hw_is_on(): the cached "enforced" flag is only trusted while the HW is ON (mem_access.c:234). */
    @Volatile
    var hwIsOn: Boolean = false

    private var enforced = false
    private var overridden = false
    private var cachedStart = 0L
    private var cachedEnd = 0L

    val isEnforcedCached: Boolean get() = enforced

    /** mem_access_is_restriction_enforced(), mem_access.c:223-252. */
    fun isRestrictionEnforced(): Boolean {
        if (overridden) return false
        if (hwIsOn && enforced) return true

        var state = STATE_DISABLED
        try {
            state = raw.reg32Read(REG_STATE)
        } catch (e: MorseUsbException) {
            if (e is MorseUsbException.Detached) throw e
            log("WARN: failed to read mem access state: ${e.message}") // mem_access.c:240
        }
        when (state) {
            STATE_RESTRICTED -> {
                if (!enforced) log("memory access restriction enforcement detected")
                enforced = true
            }
            STATE_OVERRIDDEN -> { enforced = false; overridden = true }
            else -> enforced = false
        }
        return enforced
    }

    /** mem_access_reset_cache(), mem_access.c:254. */
    fun resetCache() {
        cachedStart = 0
        cachedEnd = 0
    }

    /** mem_access_request(), mem_access.c:259-295. Throws [MemAccessException] on timeout/denial. */
    fun request(address: Int, len: Int) {
        if (!isRestrictionEnforced()) return
        if (withinFixedRegions(address, len)) return
        if (withinRegion(address, len, cachedStart, cachedEnd)) return

        var a = address.u32()
        var l = len.toLong()
        if (withinRegion(address, len, EXPAND_START, EXPAND_END)) {
            a = EXPAND_START
            l = EXPAND_END - EXPAND_START
        }

        sendRequest(a.toInt(), l.toInt())
        waitForResponse(a, l)
        cachedStart = a
        cachedEnd = a + l
    }

    private fun sendRequest(address: Int, len: Int) {
        // mem_access.c:151-188 — uses the raw bus ops (no recursion into request())
        raw.reg32Write(REG_STATUS, REQUEST_STARTED)
        raw.reg32Write(REG_ADDR, address)
        raw.reg32Write(REG_SIZE, len)
        raw.reg32Write(REG_TRGR2_SET, IRQ_BIT) // "Trigger the processing of the request"
    }

    private fun waitForResponse(address: Long, len: Long) {
        // mem_access.c:197-220: poll up to 5 ms for the status to leave STARTED.
        val expiry = clock.nowMs() + RESPONSE_TIMEOUT_MS
        var status = REQUEST_STARTED
        var first = true
        while (status == REQUEST_STARTED && (first || clock.nowMs() < expiry)) {
            if (!first) clock.sleepMs(1) // upstream busy-polls; yield instead
            status = raw.reg32Read(REG_STATUS)
            first = false
        }
        when (status) {
            REQUEST_STARTED -> throw MemAccessException("memory access response timed out (0x%08X+%d)".format(address, len))
            REQUEST_DENIED -> throw MemAccessException("memory access request denied (0x%08X+%d)".format(address, len))
            REQUEST_GRANTED, REQUEST_GRANTED_BURST -> Unit
            else -> throw MemAccessException("unknown memory access response 0x%08X".format(status))
        }
    }

    private fun withinFixedRegions(address: Int, len: Int): Boolean {
        for ((s, e) in FIXED_REGIONS) {
            if (!withinRegion(address, len, s, e)) continue
            // "If writing to digital reset, cache and restriction enforcement should be reset"
            if (address.u32() == REG_RESET) {
                enforced = false
                resetCache()
                log("reset detected, resetting the mem access")
            }
            return true
        }
        return false
    }

    companion object {
        // mem_access.c:15-23
        const val STATE_DISABLED = 0
        const val STATE_RESTRICTED = 0x494E4954
        val STATE_OVERRIDDEN = STATE_RESTRICTED.inv()
        const val REQUEST_STARTED = 0xFEEDDA7A.toInt()
        const val REQUEST_GRANTED_BURST = 0x0ACCE55B
        const val REQUEST_GRANTED = 0x00ACCE55
        const val REQUEST_DENIED = 0xBAADBAAD.toInt()
        const val RESPONSE_TIMEOUT_MS = 5L

        // MM81XX_MEM_ACCESS_REQ_BASE 0x3c20 (mm81xx.c:~43) + hw.h:46-52
        const val REG_ADDR = 0x3c20
        const val REG_SIZE = 0x3c2c
        const val REG_STATUS = 0x3c38
        const val REG_STATE = 0x3c44

        // MM81XX_REG_TRGR_BASE 0x3c00 + 0x14 (TRGR2_SET), hw.h:36; MORSE_MEM_ACCESS_IRQ_BIT = BIT(0)
        const val REG_TRGR2_SET = 0x3c14
        const val IRQ_BIT = 1

        /** MM81XX_REG_RESET, mm81xx.c:~38 */
        const val REG_RESET = 0x20ACL

        // mm81xx.c CONSTANT_REGION_0/1 and EXPANDABLE_ACCESS_*
        private val FIXED_REGIONS = listOf(
            0x20ACL to (0x20ACL + 4),
            0x3C00L to (0x3C6CL + 4),
        )
        const val EXPAND_START = 0x00170000L
        const val EXPAND_END = 0x00180000L - 64

        private fun Int.u32(): Long = toLong() and 0xFFFFFFFFL

        /** mem_access_is_within_region(), mem_access.c:50-65 */
        internal fun withinRegion(address: Int, len: Int, start: Long, end: Long): Boolean {
            if (len < 0) return false
            val a = address.u32()
            if (a > 0xFFFFFFFFL - len) return false
            if (a < start || a >= end) return false
            if (a + len > end) return false
            return true
        }
    }
}

class MemAccessException(message: String) : Exception(message)
