// SPDX-License-Identifier: GPL-2.0-or-later
//
// S1G (802.11ah) channel plan: operating classes, channel numbers, frequencies and primary-channel arithmetic.
//
// Port of the reference tables in Morse's hostap fork, tag mm8108-2.2.3, src/utils/morse.c:
//   struct ah_class rows us1..us4            (morse.c:831-918)
//   morse_s1g_op_class_valid                 (:1598)   local vs. global operating class numbers
//   morse_s1g_ch_to_op_class                 (:2383)   class for (width, country, channel)
//   morse_s1g_op_class_chan_to_freq          (:2037)   freq = start + channel * S1G_CHAN_SEP_KHZ
//   morse_calculate_primary_s1g_channel      (:2330)   primary channel number (non-AU, non-JP countries)
//   morse_check_valid_s1g_prim_1Mhz_chan_index (:2415) idx <= bw - 1
// Channel numbers follow IEEE 802.11-2020 Annex E: centre frequency = start + 0.5 MHz * channel number.
//
// Only the US family is ported so far. Adding a country is adding rows to [classes] (copy them from morse.c) and a
// test; nothing else in halow-core knows about frequencies.
package com.openmanet.halow.core.s1g

/** One row of Morse's `struct ah_class` table. */
class S1gClass(
    /** Local ("S1G") operating class number: the index into Morse's class table. */
    val localClass: Int,
    /** Global operating class (IEEE 802.11-2020 Annex E) for this width and band. */
    val globalClass: Int,
    val widthMhz: Int,
    val startKhz: Int,
    val countries: Set<String>,
    val channels: Set<Int>,
) {
    fun hasChannel(ch: Int) = ch in channels
    fun centreKhz(ch: Int): Int {
        require(hasChannel(ch)) { "channel $ch is not in S1G class $localClass" }
        return startKhz + ch * S1gPlan.CHAN_SEP_KHZ
    }

    override fun toString() = "class $localClass/$globalClass ${widthMhz}MHz"
}

object S1gPlan {
    /** S1G_CHAN_SEP_KHZ: adjacent channel numbers are 500 kHz apart. */
    const val CHAN_SEP_KHZ = 500
    const val CHAN_MIN = 1
    const val CHAN_MAX = 96 // S1G_CHAN_COUNT - 1

    private val US_FAMILY = setOf("US", "CA", "BR", "MX", "BS", "BB", "BZ", "CR", "GY", "HN", "JM", "NI", "PA")

    val classes: List<S1gClass> = listOf(
        S1gClass(1, 68, 1, 902_000, US_FAMILY, (1..51 step 2).toSet()),
        S1gClass(2, 69, 2, 902_000, US_FAMILY, setOf(2, 6, 10, 14, 18, 22, 26, 30, 34, 38, 42, 46, 50)),
        S1gClass(3, 70, 4, 902_000, US_FAMILY, setOf(8, 16, 24, 32, 40, 48)),
        S1gClass(4, 71, 8, 902_000, US_FAMILY, setOf(12, 28, 44)),
    )

    val countries: Set<String> get() = classes.flatMapTo(sortedSetOf()) { it.countries }

    fun isSupported(country: String) = country.uppercase() in countries

    /** morse_s1g_op_class_valid for a *local* class number. */
    fun localClass(n: Int): S1gClass? = classes.firstOrNull { it.localClass == n }

    /**
     * Global operating class numbers occupy 48..77 (plus Morse's 195/196); several local classes can share one, so a
     * country and channel are needed to pick the row (morse_s1g_op_class_global_search_validate_chan).
     */
    fun isGlobalClassNumber(n: Int) = n in 48..77 || n == 195 || n == 196

    /** Resolve an operating class given either as local or global number. */
    fun resolveClass(opClass: Int, country: String, channel: Int): S1gClass? {
        val cc = country.uppercase()
        localClass(opClass)?.let { return if (cc in it.countries && it.hasChannel(channel)) it else null }
        if (!isGlobalClassNumber(opClass)) return null
        return classes.firstOrNull { it.globalClass == opClass && cc in it.countries && it.hasChannel(channel) }
    }

    /** morse_s1g_ch_to_op_class: the class a channel of [widthMhz] belongs to in [country]. */
    fun classFor(country: String, widthMhz: Int, channel: Int): S1gClass? {
        val cc = country.uppercase()
        return classes.firstOrNull { it.widthMhz == widthMhz && cc in it.countries && it.hasChannel(channel) }
    }

    /** Channels usable for [widthMhz] in [country], ascending. */
    fun channels(country: String, widthMhz: Int): List<Int> =
        classes.filter { it.widthMhz == widthMhz && country.uppercase() in it.countries }
            .flatMap { it.channels }.sorted()

    fun widths(country: String): List<Int> =
        classes.filter { country.uppercase() in it.countries }.map { it.widthMhz }.distinct().sorted()

    /** Inverse of [S1gClass.centreKhz]: the channel number at [freqKhz], or null if it is not on the plan. */
    fun channelAt(cls: S1gClass, freqKhz: Int): Int? {
        val d = freqKhz - cls.startKhz
        if (d <= 0 || d % CHAN_SEP_KHZ != 0) return null
        return (d / CHAN_SEP_KHZ).takeIf { cls.hasChannel(it) }
    }

    /** morse_check_valid_s1g_prim_1Mhz_chan_index: the index counts 1 MHz sub-channels of the operating channel. */
    fun isValidPrimaryIndex(opBwMhz: Int, idx: Int) = idx in 0 until opBwMhz

    /**
     * morse_calculate_primary_s1g_channel (morse.c:2330): the channel number reported as "primary" in the S1G
     * Operation element. A 1 MHz primary is the numbered 1 MHz channel; a 2 MHz primary is the numbered 2 MHz
     * channel. Not valid for AU/JP channelization, which are not ported.
     */
    fun primaryChannel(opBwMhz: Int, primBwMhz: Int, opChannel: Int, prim1MhzIdx: Int): Int {
        val loc = prim1MhzIdx % 2
        return when (opBwMhz) {
            1 -> opChannel
            2 -> if (primBwMhz == 1) opChannel + (if (loc == 0) -1 else 1) else opChannel
            4 -> if (primBwMhz == 1) (2 * prim1MhzIdx) - 3 + opChannel else (prim1MhzIdx / 2) * 4 - 2 + opChannel
            8 -> if (primBwMhz == 1) (2 * prim1MhzIdx) - 7 + opChannel else (prim1MhzIdx / 2) * 4 - 6 + opChannel
            else -> throw IllegalArgumentException("primary channel for a $opBwMhz MHz operating channel is not defined")
        }
    }
}
