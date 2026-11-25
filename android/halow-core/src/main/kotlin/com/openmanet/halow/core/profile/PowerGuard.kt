// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.profile

/**
 * The most power a phone's dongle can be fed with, found by itself.
 *
 * The dongle's transmit current is large next to what a phone's USB port, and the bus-powered hubs between the two,
 * can give (3.3 V at 243 to 279 mA at 1 and 2 MHz, MM8108 data sheet table 16, on top of 51 mA). A dongle that is asked
 * for more than its supply can sustain hangs: the chip stops answering while the USB side stays up, the mesh dies, and
 * only a USB reset brings it back (seen on both phones at 24 dBm, never at 18). Which level a given phone, cable and
 * hub chain can carry cannot be known in advance, and a person should not have to find out in the field.
 *
 * So the app steps down by itself. Each time the radio hangs, the level it was running at is lowered by one step of
 * the power list (24, 21, 18, 15, 12) and kept for that phone and channel width, never below [FLOOR_DBM]: a radio that
 * still hangs there has another cause, and a power cut would only cost range. The person can lift the cap again from
 * the radio settings (a better supply, a direct connection).
 */
object PowerGuard {
    /** The lowest level the guard goes to. At or below it a hang is not put down to the supply. */
    const val FLOOR_DBM = 12

    /** The levels the guard steps through, highest first (the power list's own steps). */
    private val LADDER = listOf(24, 21, 18, 15, 12)

    /**
     * The cap to keep after the radio hung while running at [appliedDbm], given the cap already kept ([cap], if any):
     * the highest level below what it was running at, never below [FLOOR_DBM], never above the cap already kept.
     * Null when there is nothing lower to go to (it already runs at the floor or below).
     */
    fun capAfterHang(appliedDbm: Int, cap: Int?): Int? {
        val running = if (cap != null) minOf(appliedDbm, cap) else appliedDbm
        if (running <= FLOOR_DBM) return null
        return LADDER.firstOrNull { it < running }?.coerceAtLeast(FLOOR_DBM)
    }

    /**
     * The profile's power setting with the cap applied: what the mesh is started with. A profile with no setting
     * ("maximum") gets the cap itself; a setting above the cap is cut to it; anything at or under it stays.
     */
    fun setting(profileSetting: Int?, cap: Int?): Int? =
        when {
            cap == null -> profileSetting
            profileSetting == null || profileSetting > cap -> cap
            else -> profileSetting
        }

    /** True if the cap is actually holding the radio below what the profile and the radio's limit would give. */
    fun isHolding(profileSetting: Int?, limitDbm: Int, cap: Int?): Boolean =
        cap != null && cap < minOf(profileSetting ?: limitDbm, limitDbm)
}
