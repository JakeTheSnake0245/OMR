// SPDX-License-Identifier: GPL-2.0-or-later
//
// S1G channel plan + the radio settings the OpenMANET web GUI exposes for a HaLow radio.
// Channel table: morse_driver tag mm8108-2.2.3, dot11ah/s1g_channels_rules.c:1624-1676 (us_s1g_channels).
package com.openmanet.halow.core.radio

/** One S1G channel: IEEE channel number, width, and centre frequency. */
data class S1gChannel(val number: Int, val bandwidthMhz: Int) {
    /** 802.11ah US plan: centre = 902 MHz + 0.5 MHz x channel number (1 MHz ch 1 = 902.5, 2 MHz ch 46 = 925). */
    val centerMhz: Double get() = 902.0 + 0.5 * number

    val label: String
        get() = "ch $number · ${"%.1f".format(centerMhz).removeSuffix(".0")} MHz"
}

object S1gChannels {
    /** The channels a US-regdom MM81xx will accept, straight from the driver's table. */
    val US: List<S1gChannel> = buildList {
        for (n in 1..51 step 2) add(S1gChannel(n, 1))
        for (n in listOf(2, 6, 10, 14, 18, 22, 26, 30, 34, 38, 42, 46, 50)) add(S1gChannel(n, 2))
        for (n in listOf(8, 16, 24, 32, 40, 48)) add(S1gChannel(n, 4))
        for (n in listOf(12, 28, 44)) add(S1gChannel(n, 8))
    }

    val usBandwidthsMhz: List<Int> = listOf(1, 2, 4, 8)

    /** Only the US plan is encoded so far; other regdoms are P2+ (driver tables exist for each). */
    fun forCountry(country: String): List<S1gChannel>? = if (country.uppercase() == "US") US else null

    fun channelsFor(country: String, bandwidthMhz: Int): List<S1gChannel> =
        forCountry(country)?.filter { it.bandwidthMhz == bandwidthMhz } ?: emptyList()

    fun find(country: String, number: Int, bandwidthMhz: Int): S1gChannel? =
        channelsFor(country, bandwidthMhz).firstOrNull { it.number == number }
}

/**
 * HaLow radio settings, named after the OpenMANET/OpenWrt `wireless` options they correspond to
 * (`country`, `channel`, bandwidth, `mesh_id`, `key`, `txpower`, `mesh_rssi_threshold`, `beacon_int`,
 * `mesh_fwding`). The SAE key is deliberately NOT part of this value: it lives only in encrypted storage,
 * and [toString] therefore can't leak it.
 */
data class RadioConfig(
    val country: String = "US",
    val channel: Int = 46,
    val bandwidthMhz: Int = 2,
    val meshId: String = "openmanet",
    val txPowerDbm: Int = 27,
    val meshRssiThresholdDbm: Int = -100,
    val beaconIntervalTu: Int = 1000,
    /** HWMP path forwarding. OpenMANET sets this off because batman-adv does the routing. */
    val meshForwarding: Boolean = false,
) {
    fun validate(saeKey: String?): List<String> = buildList {
        if (!Regex("[A-Za-z]{2}").matches(country)) add("Country must be two letters")
        else if (S1gChannels.forCountry(country) == null) add("Only the US channel plan is built in so far")
        else if (S1gChannels.find(country, channel, bandwidthMhz) == null) {
            add("Channel $channel is not a $bandwidthMhz MHz channel in $country")
        }
        if (meshId.isEmpty() || meshId.toByteArray(Charsets.UTF_8).size > 32) add("Mesh ID must be 1-32 bytes")
        if (saeKey != null && saeKey.length !in 8..63) add("SAE key must be 8-63 characters")
        if (txPowerDbm !in 0..30) add("TX power must be 0-30 dBm")
        if (meshRssiThresholdDbm !in -120..-30) add("RSSI threshold must be between -120 and -30 dBm")
        if (beaconIntervalTu !in 100..10_000) add("Beacon interval must be 100-10000 TU")
    }

    val channelInfo: S1gChannel? get() = S1gChannels.find(country, channel, bandwidthMhz)

    /** Short human summary, e.g. "US · ch 46 · 925 MHz · 2 MHz · mesh 'openmanet'". */
    fun summary(): String =
        "$country · " + (channelInfo?.label ?: "ch $channel") + " · $bandwidthMhz MHz · mesh '$meshId' · $txPowerDbm dBm"
}
