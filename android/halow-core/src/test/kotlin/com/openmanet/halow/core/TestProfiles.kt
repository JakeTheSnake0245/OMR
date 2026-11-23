// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.s1g.Cap
import com.openmanet.halow.core.s1g.ChipCapabilities

/**
 * Network-specific values exist only here. [hd01] reproduces the HT-HD01 fleet's mesh (measured on air: ch 46,
 * 2 MHz, 1 MHz primary at index 0, 1000 TU beacons) and is the golden fixture the byte-exact tests compare against.
 */
object TestProfiles {
    const val HD01_MESH_ID = "openmanet"

    /** A throwaway password for tests; it is not any real network's key. */
    const val TEST_PASSWORD = "fixture-password-not-a-real-key"

    fun hd01() = MeshProfile(
        id = "hd01", name = "HD01 fleet", meshId = HD01_MESH_ID, country = "US",
        channel = 46, opBwMhz = 2, primBwMhz = 1, prim1MhzIdx = 0,
    )

    /** A second, different network: 4 MHz operating channel 40 with a 2 MHz primary in the upper half. */
    fun fourMhz() = MeshProfile(
        id = "wide", name = "Wide test mesh", meshId = "wide-mesh", country = "US",
        channel = 40, opBwMhz = 4, primBwMhz = 2, prim1MhzIdx = 2, beaconIntervalTu = 500,
    )

    fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /** The capabilities an HT-HD01 reported in its beacon: decoding those 15 bytes gives exactly these flags. */
    val hd01Caps: ChipCapabilities = ChipCapabilities.of(
        Cap.MHZ_2, Cap.MHZ_4, Cap.MHZ_8, Cap.SGI, Cap.TRAVELING_PILOT_ONE_STREAM, Cap.STA_TYPE_NON_SENSOR,
        Cap.AMPDU, Cap.AMSDU, Cap.DUPLICATE_1MHZ, ampduMss = 7, maxAmpduExp = 3,
    )

    /** The S1G Capabilities body in that HD01 beacon, captured on air. */
    val hd01CapsBytes: ByteArray = hex("9e0040f8800c00020000fd00fa0100")
}
