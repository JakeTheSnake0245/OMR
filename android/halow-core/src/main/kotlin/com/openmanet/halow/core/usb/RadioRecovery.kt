// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.usb

/**
 * When to try again after the radio stops answering while Android still lists the dongle.
 *
 * Why this exists: the dongles sit behind USB hubs on the test phones, and a hub (or the phone's port) can drop a
 * transfer storm or glitch for a moment without the device ever disappearing from the bus. The driver then decides the
 * device has vanished (a run of failing interrupt transfers, as morse_usb_int_handler does), but Android sends no
 * detach, so nothing ever started the radio again: the mesh stayed dead until somebody replugged the dongle. The app
 * now closes the dead session, stops the mesh cleanly and asks this policy how long to wait before opening the
 * dongle and booting the firmware again.
 *
 * The waits grow (a hung chip needs time, and a boot loop would only heat the dongle), stop after [maxAttempts]
 * (then a replug is the answer) and start over once a restarted radio has been stable for [stableAfterMs].
 */
class RadioRecovery(
    private val startMs: Long = 2_000,
    private val maxMs: Long = 30_000,
    private val maxAttempts: Int = 40,
    private val stableAfterMs: Long = 120_000,
) {
    var attempts = 0
        private set

    /** The wait before the next attempt, or null once it is time to give up and ask for a replug. */
    fun nextDelayMs(): Long? {
        if (attempts >= maxAttempts) return null
        val shift = attempts.coerceAtMost(30)
        attempts++
        return minOf(maxMs, startMs shl shift.coerceAtMost(20))
    }

    /** True once a restarted radio has run for long enough that the next fault is a new one. */
    fun isStable(upMs: Long): Boolean = upMs >= stableAfterMs

    /** A restarted radio proved stable (or the dongle was unplugged and plugged back in): start over. */
    fun reset() {
        attempts = 0
    }
}
