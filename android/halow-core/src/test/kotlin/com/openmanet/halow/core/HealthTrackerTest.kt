// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.chip.HealthTracker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HealthTrackerTest {
    private val gone = "chip ID changed: 0x00000000 != 0x00000809" // what the S22 logged for as long as nobody restarted it

    @Test
    fun `a healthy radio is never restarted`() {
        val t = HealthTracker()
        repeat(100) { assertFalse(t.record(null)) }
        assertEquals(0, t.failuresInARow)
    }

    @Test
    fun `a chip that reads back zeros is restarted at the second check in a row`() {
        val t = HealthTracker()
        assertFalse(t.record(gone))
        assertTrue(t.record(gone))
        assertTrue(HealthTracker.chipGone("host table magic lost"))
    }

    @Test
    fun `a slow answer under load needs three in a row`() {
        val t = HealthTracker()
        assertFalse(t.record("health check failed: command timed out"))
        assertFalse(t.record("health check failed: command timed out"))
        assertTrue(t.record("health check failed: command timed out"))
    }

    @Test
    fun `one good check starts the count over`() {
        val t = HealthTracker()
        assertFalse(t.record(gone))
        assertFalse(t.record(null))
        assertFalse(t.record(gone), "a single failure after a good check is not enough")
        assertTrue(t.record(gone))
    }

    @Test
    fun `a mix counts as one run and the latest failure decides how long it may be`() {
        val t = HealthTracker()
        assertFalse(t.record("health check failed: command timed out"))
        assertTrue(t.record(gone), "the chip no longer answers: the second failure is enough")
    }

    @Test
    fun `reset forgets earlier failures`() {
        val t = HealthTracker()
        assertFalse(t.record(gone))
        t.reset()
        assertFalse(t.record(gone))
    }
}
