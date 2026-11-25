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
 * The waits grow (a hung chip needs time, and a boot loop would only heat the dongle), and start over once a
 * restarted radio has been stable for [stableAfterMs]. After [maxAttempts] quick tries it does not give up: a phone that
 * nobody is watching must not end up waiting for a replug, and a dongle that was starved by a flat battery or a loose hub
 * often comes back later. It tries again every [patientMs] for as long as the dongle is plugged in ([patientMs] of 0
 * gives up instead, as it used to).
 */
class RadioRecovery(
    private val startMs: Long = 2_000,
    private val maxMs: Long = 30_000,
    private val maxAttempts: Int = 40,
    private val stableAfterMs: Long = 120_000,
    private val patientMs: Long = 300_000,
) {
    var attempts = 0
        private set

    /** True once the quick tries are used up and it is down to the slow, endless ones. */
    val patient: Boolean get() = attempts >= maxAttempts && patientMs > 0

    /** The wait before the next attempt, or null if it is time to give up and ask for a replug (only with no patient phase). */
    fun nextDelayMs(): Long? {
        if (attempts >= maxAttempts) {
            if (patientMs <= 0) return null
            if (attempts < Int.MAX_VALUE) attempts++
            return patientMs
        }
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
