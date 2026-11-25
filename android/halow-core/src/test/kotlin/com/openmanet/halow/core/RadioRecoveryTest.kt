// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.usb.RadioRecovery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RadioRecoveryTest {
    @Test
    fun `waits grow from two seconds to a ceiling of thirty`() {
        val r = RadioRecovery()
        assertEquals(listOf(2_000L, 4_000, 8_000, 16_000, 30_000, 30_000, 30_000), List(7) { r.nextDelayMs() })
    }

    @Test
    fun `with no patient phase it gives up after the limit and asks for a replug`() {
        val r = RadioRecovery(maxAttempts = 3, patientMs = 0)
        repeat(3) { assertEquals(true, r.nextDelayMs() != null) }
        assertNull(r.nextDelayMs())
        assertNull(r.nextDelayMs())
        assertFalse(r.patient)
    }

    @Test
    fun `by default it never gives up and after the quick tries it tries every five minutes`() {
        val r = RadioRecovery()
        assertFalse(r.patient)
        repeat(40) { assertTrue(r.nextDelayMs()!! <= 30_000) }
        assertTrue(r.patient)
        repeat(100) { assertEquals(300_000L, r.nextDelayMs()) }
        r.reset() // a restarted radio that stays up starts over with the quick tries
        assertFalse(r.patient)
        assertEquals(2_000L, r.nextDelayMs())
    }

    @Test
    fun `a radio that stayed up long enough starts the schedule over`() {
        val r = RadioRecovery()
        repeat(4) { r.nextDelayMs() }
        assertEquals(4, r.attempts)
        assertFalse(r.isStable(119_999))
        assertTrue(r.isStable(120_000))
        r.reset()
        assertEquals(0, r.attempts)
        assertEquals(2_000L, r.nextDelayMs())
    }

    @Test
    fun `huge attempt counts cannot overflow the shift`() {
        val r = RadioRecovery(maxAttempts = Int.MAX_VALUE)
        var last = 0L
        repeat(200) { last = r.nextDelayMs()!! }
        assertEquals(30_000L, last)
    }
}
