// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.profile

import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The radio power levels offered to the user, and the ceiling they are cut at.
 *
 * Why a list and not a number to type: the dongle cannot do what a typed number may ask. The profile used to say 25 dBm,
 * the firmware applied 24 ("tx power set to 24.0 dBm (profile asked for 25)"), and on the S21 the first transmit at that
 * power took the dongle off the USB bus within a second, again and again, while a lower setting was never tried.
 *
 * Where the numbers come from (checked 2026-11-24):
 *  - the MM8108 module: Morse Micro's own staff say "24 dBm is the maximum the module can transmit", backed off by
 *    bandwidth and rate (the module data sheet lists 25.0 dBm at 2 MHz and 22.5 dBm at 4 and 8 MHz at the lowest rate,
 *    before any regional backoff), and `iw` on the module shows 24 dBm at 1 and 2 MHz and 22 dBm at 4 MHz;
 *  - on the dongle the firmware answered "24.0 dBm" for US channel 46 at 2 MHz, and takes a higher request down to it;
 *  - the HD01 V2 is a different radio (MM6108 with an amplifier) quoted at 27 +-1 dBm (V1: 21 +-1); its live
 *    `iw dev wlh0 info` reads 27.00 dBm. A dongle at its maximum is therefore the weaker side of a link by 3 dB or more;
 *  - the transmit current of the module is large next to a bus-powered hub's share: 243 to 279 mA at 3.3 V for 1 and
 *    2 MHz at the lowest rate, 160 mA at 4 MHz, 132 mA at 8 MHz (data sheet table 6), so lower levels are the cure for a
 *    dongle that drops off the bus on a weak supply;
 *  - the regulations: US and Canada allow 30 dBm conducted (47 CFR 15.247(b)(3), ISED the same) with up to 6 dBi of
 *    antenna gain, far above the module's own limit. Elsewhere the firmware applies the country's limit and says so
 *    when the channel is set; until it has said, the list stops at a conservative [UNKNOWN_COUNTRY_LIMIT_DBM].
 */
object TxPower {
    /** One entry of the list. [tier] picks the hint the UI shows with it. */
    data class Level(val dbm: Int, val tier: Tier) {
        val milliwatts: Int get() = mw(dbm)
    }

    enum class Tier {
        /** The most the radio will do here. */
        MAX,
        STRONG,
        BALANCED,
        EFFICIENT,
        SHORT,
        LOWEST,
    }

    /** What the MM8108 module can transmit at best, by operating bandwidth. */
    fun moduleMaxDbm(bwMhz: Int): Int = if (bwMhz <= 2) 24 else 22

    /** Countries where the regulatory limit is far above the module's own, so the module is what limits. */
    private val FULL_POWER = setOf("US", "CA")

    /** Used for any other country until the radio itself has reported what it allows there. */
    const val UNKNOWN_COUNTRY_LIMIT_DBM = 14

    /** The levels offered below the maximum, in dBm. Each step of 3 dB doubles or halves the power. */
    private val STEPS = listOf(21, 18, 15, 12, 9, 6)

    /**
     * The most this radio transmits for [country] at operating bandwidth [bwMhz], in whole dBm. [learned] is what the
     * firmware answered when it last set a channel for this country and bandwidth, if it ever did (it is the radio's
     * own word and wins, but never above what the module can do).
     */
    fun limitDbm(country: String, bwMhz: Int, learned: Double?): Int {
        val module = moduleMaxDbm(bwMhz)
        if (learned != null && learned > 0) return minOf(floor(learned).toInt(), module)
        return if (country.uppercase() in FULL_POWER) module else minOf(UNKNOWN_COUNTRY_LIMIT_DBM, module)
    }

    /** The levels below the maximum that are allowed under [limit], strongest first. The maximum itself is "default". */
    fun levels(limit: Int): List<Level> =
        STEPS.filter { it < limit }.map { Level(it, tierOf(it)) }

    /** The entry for "no override": whatever the firmware allows, which is [limit]. */
    fun maximum(limit: Int): Level = Level(limit, Tier.MAX)

    /**
     * What a stored setting means under [limit]: null (no override) and a value at or above the limit are both "the
     * maximum"; anything else is that level, in the list or not (an old custom number).
     */
    fun levelOf(setting: Int?, limit: Int): Level =
        if (setting == null || setting >= limit) maximum(limit) else Level(setting, tierOf(setting))

    /** True if [setting] asks for more than the radio will do, so the radio will use [limit] instead. */
    fun isAboveLimit(setting: Int?, limit: Int): Boolean = setting != null && setting > limit

    private fun tierOf(dbm: Int): Tier =
        when {
            dbm >= 21 -> Tier.STRONG
            dbm >= 18 -> Tier.BALANCED
            dbm >= 15 -> Tier.EFFICIENT
            dbm >= 12 -> Tier.SHORT
            else -> Tier.LOWEST
        }

    /** dBm to milliwatts, rounded: 24 dBm is about 251 mW, 18 dBm about 63 mW. */
    fun mw(dbm: Int): Int = 10.0.pow(dbm / 10.0).roundToInt()
}
