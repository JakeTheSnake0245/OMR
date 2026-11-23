// SPDX-License-Identifier: GPL-2.0-or-later
//
// The mesh network a radio joins, as data. Nothing about a particular network lives in code: the wpa_supplicant
// configuration, the chip channel, the beacon contents and the S1G elements are all generated from a [MeshProfile]
// through the ported channel plan (s1g/). The SAE password is deliberately *not* part of this class — it never leaves
// the Keystore-backed secret store except to build the supplicant configuration at start-up.
package com.openmanet.halow.core.profile

import com.openmanet.halow.core.s1g.S1gOperatingChannel
import java.util.UUID

enum class BatmanAlgorithm { BATMAN_V, BATMAN_IV }

sealed interface Addressing {
    /** Ask a node on the mesh for an address (DHCP over bat0), the way OpenMANET clients do. */
    data object Dhcp : Addressing

    /** A fixed address, also used when DHCP finds no server. */
    data class Static(val address: String, val prefixLength: Int, val gateway: String? = null) : Addressing
}

/**
 * Mesh Beacon Collision Avoidance (802.11-2020 §14.12): bit 0 TBTT selection, bit 1 TBTT adjustment. The softMAC
 * firmware schedules host-generated mesh beacons through TBTT selection and halts if asked to beacon without it (seen on
 * an MM8108: MESH_CONFIG START asserts with MBCA off), so bit 0 is on by default — as in the Linux driver's own default.
 */
data class MbcaOptions(
    val config: Int = 1,
    val minBeaconGapMs: Int = 25,
    val tbttAdjIntervalSec: Int = 60,
    val beaconTimingReportInterval: Int = 10,
    val mbssStartScanDurationMs: Int = 2048,
)

data class DynamicPeering(val enabled: Boolean = false, val rssiMargin: Int = 5, val blacklistTimeoutS: Int = 300)

data class MeshProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    /** The mesh ID (the "SSID" of a mesh), 1-32 bytes. */
    val meshId: String,
    /** Regulatory domain (ISO 3166 alpha-2): selects the S1G channel plan and the supplicant's country. */
    val country: String,
    /** S1G channel number of the operating channel (IEEE 802.11-2020 Annex E). */
    val channel: Int,
    val opBwMhz: Int,
    /** Width of the primary channel (1 or 2 MHz) and which 1 MHz sub-channel of the operating channel it uses. */
    val primBwMhz: Int,
    val prim1MhzIdx: Int,
    val beaconIntervalTu: Int = 1000,
    val dtimPeriod: Int = 1,
    val mbca: MbcaOptions = MbcaOptions(),
    val dynamicPeering: DynamicPeering = DynamicPeering(),
    /** dBm below which a neighbour is not peered with; 0 disables the check. */
    val meshRssiThreshold: Int = 0,
    val maxPeerLinks: Int = 20,
    val peerLinkInactivitySeconds: Int = 300,
    /** 802.11s path selection/forwarding. Off when a layer-2.5 protocol (batman-adv) does the routing. */
    val forwarding: Boolean = false,
    val batmanAlgorithm: BatmanAlgorithm = BatmanAlgorithm.BATMAN_V,
    val addressing: Addressing = Addressing.Dhcp,
    /** Conducted TX power override in dBm; null leaves the regulatory/firmware default. */
    val txPowerDbm: Int? = null,
    /** SAE hash-to-element policy for wpa_supplicant (`sae_pwe`): 0 hunt-and-peck, 1 H2E only, 2 both. */
    val saePwe: Int = 2,
) {
    class Invalid(val problems: List<String>) : IllegalArgumentException(problems.joinToString("; "))

    /** Everything wrong with the profile; empty means it resolves. */
    fun validate(): List<String> {
        val errs = ArrayList<String>()
        if (name.isBlank()) errs += "name is empty"
        val idBytes = meshId.toByteArray(Charsets.UTF_8).size
        if (idBytes !in 1..32) errs += "mesh ID must be 1-32 bytes (is $idBytes)"
        if (meshId.any { it.code < 0x20 || it.code == 0x7F }) errs += "mesh ID contains control characters"
        if (country.length != 2 || !country.all { it.isLetter() }) errs += "country must be a two-letter code"
        if (errs.isEmpty() || errs.none { it.startsWith("country") }) {
            runCatching { S1gOperatingChannel.create(country, channel, opBwMhz, primBwMhz, prim1MhzIdx) }
                .exceptionOrNull()?.let { errs += it.message ?: "invalid channel" }
        }
        if (beaconIntervalTu !in 20..65535) errs += "beacon interval must be 20-65535 TU"
        if (dtimPeriod != 1) errs += "DTIM period must be 1 for a mesh point"
        if (mbca.config !in 0..3) errs += "MBCA config must be 0-3"
        else if (mbca.config and 1 == 0) errs += "MBCA TBTT selection (bit 0) must be on: the radio firmware cannot beacon a mesh without it"
        if (dynamicPeering.enabled && dynamicPeering.rssiMargin !in 3..30) errs += "dynamic peering RSSI margin must be 3-30"
        if (meshRssiThreshold !in -255..0) errs += "mesh RSSI threshold must be -255..0"
        if (maxPeerLinks !in 1..255) errs += "max peer links must be 1-255"
        if (saePwe !in 0..2) errs += "sae_pwe must be 0, 1 or 2"
        txPowerDbm?.let { if (it !in 0..36) errs += "TX power must be 0-36 dBm" }
        (addressing as? Addressing.Static)?.let {
            if (!isIpv4(it.address)) errs += "static address is not an IPv4 address"
            if (it.prefixLength !in 1..30) errs += "static prefix length must be 1-30"
            it.gateway?.let { g -> if (!isIpv4(g)) errs += "gateway is not an IPv4 address" }
        }
        return errs
    }

    fun resolve(): ResolvedMeshProfile {
        val errs = validate()
        if (errs.isNotEmpty()) throw Invalid(errs)
        return ResolvedMeshProfile(this, S1gOperatingChannel.create(country, channel, opBwMhz, primBwMhz, prim1MhzIdx))
    }

    private fun isIpv4(s: String) =
        s.split('.').let { p -> p.size == 4 && p.all { it.toIntOrNull()?.let { n -> n in 0..255 } == true } }
}

/** A validated profile plus the channel parameters derived from the channel plan. */
class ResolvedMeshProfile(val profile: MeshProfile, val channel: S1gOperatingChannel) {
    val meshIdBytes: ByteArray get() = profile.meshId.toByteArray(Charsets.UTF_8)
    val country: String get() = channel.country
}
