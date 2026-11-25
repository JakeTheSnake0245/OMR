// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.chip

/**
 * Decides when failed health checks (see [MorseHw.healthCheck], run every 30 s) mean the radio has to be restarted.
 *
 * Why this exists: a dongle can hang while its USB bridge keeps answering. Transfers then succeed but read back zeros
 * ("chip ID changed: 0x00000000 != 0x00000809"), so the USB driver never decides the device has gone and nothing
 * restarted the radio: the S22 sat dead for as long as anyone looked, with the dashboard still saying "READY".
 * Seen on the S22 five minutes into a mesh-only test at full power, the same way the earlier drops looked.
 *
 * A read that says the chip is gone (its ID or the firmware's table is no longer there) is not something a busy radio
 * does, so two of those in a row (about a minute) are enough. Any other failure, such as a command that timed out
 * under load, takes three in a row, so a radio that is only busy is not restarted. One good check starts the count over.
 */
class HealthTracker(private val chipGoneLimit: Int = 2, private val otherLimit: Int = 3) {
    private var streak = 0

    /** Number of failed checks in a row so far. */
    val failuresInARow: Int get() = streak

    /** Records one check ([failure] is [MorseHw.healthCheck]'s answer, null when healthy). True: restart the radio now. */
    fun record(failure: String?): Boolean {
        if (failure == null) {
            streak = 0
            return false
        }
        streak++
        return streak >= if (chipGone(failure)) chipGoneLimit else otherLimit
    }

    fun reset() {
        streak = 0
    }

    companion object {
        /** The failures that mean the chip itself no longer answers, as [MorseHw.healthCheck] words them. */
        fun chipGone(failure: String): Boolean =
            failure.startsWith("chip ID changed") || failure.startsWith("host table magic lost")
    }
}
