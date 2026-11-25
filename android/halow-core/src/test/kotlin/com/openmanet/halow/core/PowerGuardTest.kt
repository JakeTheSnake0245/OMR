// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.profile.PowerGuard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PowerGuardTest {
    @Test
    fun `a hang at full power steps down one level at a time`() {
        assertEquals(21, PowerGuard.capAfterHang(24, null))
        assertEquals(18, PowerGuard.capAfterHang(21, 21))
        assertEquals(15, PowerGuard.capAfterHang(18, 18))
        assertEquals(12, PowerGuard.capAfterHang(15, 15))
    }

    @Test
    fun `it never goes below the floor`() {
        assertNull(PowerGuard.capAfterHang(12, 12), "a radio that hangs at 12 dBm has another cause")
        assertNull(PowerGuard.capAfterHang(9, null))
        assertEquals(12, PowerGuard.FLOOR_DBM)
    }

    @Test
    fun `a level that is not on the list steps to the next one below it`() {
        assertEquals(21, PowerGuard.capAfterHang(23, null))
        assertEquals(18, PowerGuard.capAfterHang(20, null))
        assertEquals(24, PowerGuard.capAfterHang(25, null), "a limit above 24, a calibration file that allows more")
    }

    @Test
    fun `a hang at a power under the kept cap steps from the lower of the two`() {
        assertEquals(15, PowerGuard.capAfterHang(18, 21), "the radio was running at 18, under the cap of 21")
        assertEquals(18, PowerGuard.capAfterHang(24, 21), "a cap that is lower than what ran counts as what ran")
    }

    @Test
    fun `the cap is applied to the profile's setting`() {
        assertEquals(21, PowerGuard.setting(null, 21), "maximum becomes the cap")
        assertEquals(21, PowerGuard.setting(24, 21))
        assertEquals(18, PowerGuard.setting(18, 21), "a setting under the cap is left alone")
        assertEquals(21, PowerGuard.setting(21, 21))
        assertNull(PowerGuard.setting(null, null), "no cap and no setting: the radio's own maximum")
        assertEquals(18, PowerGuard.setting(18, null))
    }

    @Test
    fun `it says when the cap is really holding the radio back`() {
        assertTrue(PowerGuard.isHolding(null, 24, 21))
        assertTrue(PowerGuard.isHolding(24, 24, 18))
        assertFalse(PowerGuard.isHolding(18, 24, 21), "the person already chose less than the cap")
        assertFalse(PowerGuard.isHolding(null, 24, null))
        assertFalse(PowerGuard.isHolding(null, 24, 24))
        assertFalse(PowerGuard.isHolding(null, 22, 24), "the radio's limit is lower than the cap anyway")
    }
}
