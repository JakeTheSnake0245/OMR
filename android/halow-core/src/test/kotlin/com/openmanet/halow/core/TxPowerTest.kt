// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.profile.TxPower
import com.openmanet.halow.core.profile.TxPower.Tier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TxPowerTest {
    @Test
    fun `the module's limit follows the bandwidth`() {
        assertEquals(24, TxPower.moduleMaxDbm(1))
        assertEquals(24, TxPower.moduleMaxDbm(2))
        assertEquals(22, TxPower.moduleMaxDbm(4))
        assertEquals(22, TxPower.moduleMaxDbm(8))
    }

    @Test
    fun `in the US the module is the limit, and the radio's own answer wins when known`() {
        assertEquals(24, TxPower.limitDbm("US", 2, null))
        assertEquals(22, TxPower.limitDbm("us", 8, null))
        assertEquals(24, TxPower.limitDbm("CA", 1, null))
        assertEquals(24, TxPower.limitDbm("US", 2, 24.0)) // what the firmware said for ch46 at 2 MHz
        assertEquals(21, TxPower.limitDbm("US", 2, 21.5)) // a channel the firmware limits further: whole dBm, rounded down
        assertEquals(24, TxPower.limitDbm("US", 2, 0.0)) // a nonsense answer is ignored
    }

    @Test
    fun `a calibration file that allows more lifts the list, up to the chip's rating and no further`() {
        assertEquals(25, TxPower.limitDbm("US", 2, 25.5)) // the firmware's word wins over the assumed 24
        assertEquals(26, TxPower.limitDbm("US", 1, 26.0))
        assertEquals(26, TxPower.limitDbm("US", 2, 27.0)) // never above what the chip is rated for
        assertEquals(26, TxPower.CHIP_MAX_DBM)
        assertEquals(listOf(25, 24, 21, 18, 15, 12, 9, 6), TxPower.levels(26).map { it.dbm })
        assertEquals(listOf(24, 21, 18, 15, 12, 9, 6), TxPower.levels(25).map { it.dbm })
    }

    @Test
    fun `any other country stays conservative until the radio has said what it allows`() {
        assertEquals(14, TxPower.limitDbm("DE", 2, null))
        assertEquals(14, TxPower.limitDbm("JP", 1, null))
        assertEquals(20, TxPower.limitDbm("JP", 1, 20.4)) // the firmware's word lifts it
        assertEquals(26, TxPower.limitDbm("AU", 2, 30.0)) // ... but never past the chip's rating
    }

    @Test
    fun `the list is the steps below the limit, strongest first, and never offers more than the radio does`() {
        assertEquals(listOf(21, 18, 15, 12, 9, 6), TxPower.levels(24).map { it.dbm })
        assertEquals(listOf(21, 18, 15, 12, 9, 6), TxPower.levels(22).map { it.dbm }) // 4 and 8 MHz: 22 is the maximum
        assertEquals(listOf(12, 9, 6), TxPower.levels(14).map { it.dbm })
        assertEquals(listOf(6), TxPower.levels(8).map { it.dbm })
        assertEquals(emptyList(), TxPower.levels(6))
        assertTrue(TxPower.levels(24).all { it.dbm < 24 })
    }

    @Test
    fun `every level has a tier, and the milliwatts are right`() {
        val l = TxPower.levels(24).associate { it.dbm to it }
        assertEquals(Tier.STRONG, l.getValue(21).tier)
        assertEquals(Tier.BALANCED, l.getValue(18).tier)
        assertEquals(Tier.EFFICIENT, l.getValue(15).tier)
        assertEquals(Tier.SHORT, l.getValue(12).tier)
        assertEquals(Tier.LOWEST, l.getValue(9).tier)
        assertEquals(Tier.LOWEST, l.getValue(6).tier)
        assertEquals(251, TxPower.mw(24)); assertEquals(126, TxPower.mw(21)); assertEquals(63, TxPower.mw(18))
        assertEquals(32, TxPower.mw(15)); assertEquals(16, TxPower.mw(12)); assertEquals(8, TxPower.mw(9)); assertEquals(4, TxPower.mw(6))
        assertEquals(Tier.MAX, TxPower.maximum(24).tier)
        assertEquals(251, TxPower.maximum(24).milliwatts)
    }

    @Test
    fun `a stored setting is read back as the maximum, a level, or an old custom number`() {
        assertEquals(TxPower.maximum(24), TxPower.levelOf(null, 24)) // no override: the maximum
        assertEquals(TxPower.maximum(24), TxPower.levelOf(24, 24)) // an explicit 24 is the maximum too
        assertEquals(TxPower.maximum(24), TxPower.levelOf(25, 24)) // the old 25 the profile held: the radio used 24
        assertEquals(18, TxPower.levelOf(18, 24).dbm)
        assertEquals(Tier.BALANCED, TxPower.levelOf(18, 24).tier)
        assertEquals(17, TxPower.levelOf(17, 24).dbm) // not in the list, but it is what is set
        assertTrue(TxPower.isAboveLimit(25, 24))
        assertFalse(TxPower.isAboveLimit(24, 24))
        assertFalse(TxPower.isAboveLimit(null, 24))
    }
}
