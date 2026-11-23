// SPDX-License-Identifier: GPL-2.0-or-later
//
// S1G element encodings, ported from morse_driver tag mm8108-2.2.3 dot11ah/ and checked against IEEE 802.11-2020
// clause 9.4.2 (S1G Operation §9.4.2.212, S1G Beacon Compatibility §9.4.2.196, Short Beacon Interval §9.4.2.207).
//   morse_dot11ah_insert_s1g_operation              dot11ah/tx_11n_to_s1g.c:167
//   morse_dot11ah_insert_s1g_compatibility          dot11ah/tx_11n_to_s1g.c:58
//   morse_dot11ah_insert_s1g_short_beacon_interval  dot11ah/tx_11n_to_s1g.c:152
//   IEEE80211AH_S1G_OPERATION_* macros              dot11ah/dot11ah.h:106-126
//   ieee80211ah_s1g_fc_bss_bw_lookup / FC_BSS_BW_*  dot11ah/dot11ah.h:292-329
package com.openmanet.halow.core.s1g

/**
 * A validated S1G operating channel. Everything else — operating class, centre frequency, primary channel number,
 * the BSS-bandwidth bits of the beacon frame control — is *derived* from the channel plan, never entered by hand.
 */
class S1gOperatingChannel private constructor(
    val country: String,
    val cls: S1gClass,
    val channel: Int,
    val opBwMhz: Int,
    val primBwMhz: Int,
    val prim1MhzIdx: Int,
) {
    /** Local S1G operating class (what the S1G Operation element carries and `op_class` in wpa_supplicant means). */
    val opClass: Int get() = cls.localClass
    val globalOpClass: Int get() = cls.globalClass
    val freqKhz: Int get() = cls.centreKhz(channel)
    val primaryChannel: Int get() = S1gPlan.primaryChannel(opBwMhz, primBwMhz, channel, prim1MhzIdx)

    /** Global class of the primary channel: the second argument of the driver's set_s1g_op_class. */
    val primaryGlobalOpClass: Int
        get() = S1gPlan.classFor(country, primBwMhz, primaryChannel)?.globalClass
            ?: error("no S1G class for a $primBwMhz MHz primary channel $primaryChannel in $country")

    /** BSS bandwidth subfield of the S1G beacon frame control (bits 11-13): FcBssBw.bits. */
    val fcBssBwBits: Int get() = FcBssBw.bits(primBwMhz, opBwMhz)

    override fun equals(other: Any?) =
        other is S1gOperatingChannel && country == other.country && channel == other.channel && opBwMhz == other.opBwMhz &&
            primBwMhz == other.primBwMhz && prim1MhzIdx == other.prim1MhzIdx

    override fun hashCode() = listOf(country, channel, opBwMhz, primBwMhz, prim1MhzIdx).hashCode()
    override fun toString() = "$country ch$channel ${opBwMhz}MHz (primary ${primBwMhz}MHz idx $prim1MhzIdx) ${freqKhz / 1000.0} MHz"

    companion object {
        /** Validates against the channel plan (morse_s1g_verify_op_class_country_channel); throws [IllegalArgumentException]. */
        fun create(country: String, channel: Int, opBwMhz: Int, primBwMhz: Int, prim1MhzIdx: Int): S1gOperatingChannel {
            val cc = country.uppercase()
            require(S1gPlan.isSupported(cc)) { "country '$country' has no S1G channel plan in this build" }
            val cls = S1gPlan.classFor(cc, opBwMhz, channel)
                ?: throw IllegalArgumentException("channel $channel is not a valid ${opBwMhz} MHz S1G channel in $cc")
            require(primBwMhz == 1 || primBwMhz == 2) { "primary channel width must be 1 or 2 MHz" }
            require(primBwMhz <= opBwMhz) { "primary width $primBwMhz MHz exceeds the ${opBwMhz} MHz operating width" }
            require(S1gPlan.isValidPrimaryIndex(opBwMhz, prim1MhzIdx)) {
                "primary 1 MHz index $prim1MhzIdx is not valid for a $opBwMhz MHz channel (0..${opBwMhz - 1})"
            }
            val ch = S1gOperatingChannel(cc, cls, channel, opBwMhz, primBwMhz, prim1MhzIdx)
            ch.primaryGlobalOpClass // fails early if the primary channel is not on the plan
            return ch
        }

        /** Recover the channel from what wpa_supplicant hands the driver (set_s1g_channel: centre kHz and widths). */
        fun fromFrequency(country: String, freqKhz: Int, opBwMhz: Int, primBwMhz: Int, prim1MhzIdx: Int): S1gOperatingChannel {
            val cc = country.uppercase()
            val cls = S1gPlan.classes.firstOrNull { it.widthMhz == opBwMhz && cc in it.countries && S1gPlan.channelAt(it, freqKhz) != null }
                ?: throw IllegalArgumentException("$freqKhz kHz is not a $opBwMhz MHz S1G channel centre in $cc")
            return create(cc, S1gPlan.channelAt(cls, freqKhz)!!, opBwMhz, primBwMhz, prim1MhzIdx)
        }
    }
}

/** ieee80211ah_s1g_fc_bss_bw_lookup: the 3-bit BSS bandwidth indication, already shifted to bits 11-13. */
object FcBssBw {
    private const val MASK = 0x3800

    // enum (dot11ah.h:292): 1_in_2 = 0x0000, EQUAL = 0x0800, 1_in_4 = 0x1000, 2_in_4 = 0x1800,
    //                       1_in_8 = 0x2000, 2_in_8 = 0x2800, 1_in_16 = 0x3000, 2_in_16 = 0x3800
    private val table: Map<Pair<Int, Int>, Int> = mapOf(
        (1 to 1) to 0x0800, (1 to 2) to 0x0000, (1 to 4) to 0x1000, (1 to 8) to 0x2000, (1 to 16) to 0x3000,
        (2 to 2) to 0x0800, (2 to 4) to 0x1800, (2 to 8) to 0x2800, (2 to 16) to 0x3800,
        (4 to 4) to 0x0800, (8 to 8) to 0x0800, (16 to 16) to 0x0800,
    )

    fun bits(primBwMhz: Int, opBwMhz: Int): Int =
        table[primBwMhz to opBwMhz] ?: throw IllegalArgumentException("no BSS bandwidth code for primary $primBwMhz in $opBwMhz MHz")

    /** (primary, operating) widths for a frame-control value, given the primary width the receiver already knows. */
    fun decode(frameControl: Int): Int = frameControl and MASK
}

/** S1G Operation element body: channel width byte, operating class, primary channel, centre channel, basic MCS/NSS. */
class S1gOperation(
    val primBwMhz: Int,
    val opBwMhz: Int,
    /** Bit 5: the 1 MHz primary is the upper half (index is odd). */
    val primaryUpper: Boolean,
    val opClass: Int,
    val primaryChannel: Int,
    val centreChannel: Int,
    val basicMcsNss: Int,
) {
    fun toBytes(): ByteArray {
        val b0 = (if (primBwMhz == 2) 0 else 1) or (((opBwMhz - 1) shl 1) and 0x1E) or ((if (primaryUpper) 1 else 0) shl 5)
        // Basic S1G-MCS and NSS Set is two octets, high octet first as built by Morse: {0xC4, 0xCC} on the wire.
        return byteArrayOf(
            b0.toByte(), opClass.toByte(), primaryChannel.toByte(), centreChannel.toByte(),
            (basicMcsNss and 0xFF).toByte(), ((basicMcsNss shr 8) and 0xFF).toByte(),
        )
    }

    companion object {
        /** Basic S1G-MCS and NSS set Morse advertises (MCS 0-2 for one stream): bytes C4 CC. */
        const val DEFAULT_BASIC_MCS_NSS = 0xCCC4

        fun of(ch: S1gOperatingChannel) = S1gOperation(
            ch.primBwMhz, ch.opBwMhz, ch.prim1MhzIdx % 2 == 1, ch.opClass, ch.primaryChannel, ch.channel, DEFAULT_BASIC_MCS_NSS,
        )

        fun parse(body: ByteArray): S1gOperation {
            require(body.size >= 6) { "S1G Operation element needs 6 bytes, got ${body.size}" }
            val b0 = body[0].toInt() and 0xFF
            return S1gOperation(
                primBwMhz = if (b0 and 1 == 0) 2 else 1,
                opBwMhz = ((b0 and 0x1E) shr 1) + 1,
                primaryUpper = b0 and 0x20 != 0,
                opClass = body[1].toInt() and 0xFF,
                primaryChannel = body[2].toInt() and 0xFF,
                centreChannel = body[3].toInt() and 0xFF,
                basicMcsNss = (body[4].toInt() and 0xFF) or ((body[5].toInt() and 0xFF) shl 8),
            )
        }
    }
}

/** S1G Beacon Compatibility element body: capability information, beacon interval (TU x DTIM), TSF completion. */
object S1gBeaconCompat {
    fun body(capabilityInfo: Int, beaconIntervalTu: Int, dtimPeriod: Int, tsfCompletion: Int): ByteArray {
        val bi = beaconIntervalTu * dtimPeriod
        return byteArrayOf(
            capabilityInfo.toByte(), (capabilityInfo shr 8).toByte(),
            bi.toByte(), (bi shr 8).toByte(),
            tsfCompletion.toByte(), (tsfCompletion shr 8).toByte(), (tsfCompletion shr 16).toByte(), (tsfCompletion shr 24).toByte(),
        )
    }
}

/** S1G Short Beacon Interval element body: the interval of short beacons in TU. */
object S1gShortBeaconInterval {
    fun body(beaconIntervalTu: Int) = byteArrayOf(beaconIntervalTu.toByte(), (beaconIntervalTu shr 8).toByte())
}
