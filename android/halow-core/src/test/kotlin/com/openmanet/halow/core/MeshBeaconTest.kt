// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.capture.S1gFrames
import com.openmanet.halow.core.mesh.MeshBeacon
import com.openmanet.halow.core.mesh.MeshBeaconParams
import com.openmanet.halow.core.mesh.MeshConfigIe
import com.openmanet.halow.core.s1g.S1gCapabilities
import com.openmanet.halow.core.s1g.S1gOperatingChannel
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class MeshBeaconTest {
    /** A real beacon captured from an HT-HD01 on ch 46 (2 MHz, 1 MHz primary), without the 4-byte FCS. */
    private val hd01Beacon = hex(
        "1c400000" + "ecb50aff8c22" + "48c3e7e3" + "00" +
            "d508" + "5000e80300000000" + "0502" + "0001" +
            "d90f" + "9e0040f8800c00020000fd00fa0100" +
            "e806" + "03022d2ec4cc" + "d602" + "e803" + "0000" +
            "3014" + "0100000fac040100000fac040100000fac08c000" +
            "7209" + "6f70656e6d616e6574" + "7107" + "01010001010111",
    )

    private val rsn = hex("3014" + "0100000fac040100000fac040100000fac08c000")
    private val ch = TestProfiles.hd01().resolve().channel

    private fun params(sa: String = "ecb50aff8c22", meshConfig: MeshConfigIe = MeshConfigIe(), rsnElement: ByteArray? = rsn) = MeshBeaconParams(
        sa = hex(sa), meshId = TestProfiles.HD01_MESH_ID.toByteArray(), beaconIntervalTu = 1000, dtimPeriod = 1,
        channel = ch, rsnElement = rsnElement, meshConfig = meshConfig, s1gCapabilities = TestProfiles.hd01CapsBytes,
    )

    @Test
    fun `reproduces a real HD01 beacon byte for byte`() {
        // the HD01 is a mesh gate and has MBCA on; neither affects how the element is encoded
        val ours = MeshBeacon.build(params(meshConfig = MeshConfigIe(connectedToMeshGate = true, mbcaEnabled = true)), timestampUs = 0xE3E7C348L)
        assertContentEquals(hd01Beacon, ours)
    }

    @Test
    fun `the same beacon results when the capabilities come from the chip flags and the channel from the plan`() {
        val p = MeshBeaconParams(
            sa = hex("ecb50aff8c22"), meshId = "openmanet".toByteArray(), beaconIntervalTu = 1000, dtimPeriod = 1,
            channel = S1gOperatingChannel.create("US", 46, 2, 1, 0), rsnElement = rsn,
            meshConfig = MeshConfigIe(connectedToMeshGate = true, mbcaEnabled = true),
            s1gCapabilities = S1gCapabilities.build(TestProfiles.hd01Caps),
        )
        assertContentEquals(hd01Beacon, MeshBeacon.build(p, 0xE3E7C348L))
    }

    @Test
    fun `our own beacon parses with the same summariser used on the air capture`() {
        val s = S1gFrames.summarize(MeshBeacon.build(params(sa = "0cbf74002be6"), 1234))
        assertEquals("s1g-beacon", s.kind)
        assertEquals("0c:bf:74:00:2b:e6", s.source)
        assertEquals("openmanet", s.meshId)
    }

    @Test
    fun `mesh configuration flags`() {
        // peerings count occupies bits 1-6; capability bit 0 accepts peers, bit 3 forwards, bit 4 is MBCA
        val c = MeshConfigIe(numPeerings = 3, acceptingPeerings = true, forwarding = true, mbcaEnabled = true).toBytes()
        assertEquals(0x06, c[5].toInt())
        assertEquals(0x19, c[6].toInt())
        assertEquals(0x00, MeshConfigIe(acceptingPeerings = false).toBytes()[6].toInt())
    }

    @Test
    fun `an open mesh has no security bit and no RSN element`() {
        val b = MeshBeacon.build(params(meshConfig = MeshConfigIe(authenticationProtocol = 0), rsnElement = null), 0)
        assertEquals(0x001C, (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8))
    }

    @Test
    fun `a 4 MHz network advertises its own channel in the operation element and frame control`() {
        val wide = TestProfiles.fourMhz().resolve()
        val p = MeshBeaconParams(
            sa = hex("0cbf74002be6"), meshId = wide.meshIdBytes, beaconIntervalTu = 500, dtimPeriod = 1,
            channel = wide.channel, rsnElement = rsn, meshConfig = MeshConfigIe(), s1gCapabilities = TestProfiles.hd01CapsBytes,
        )
        val b = MeshBeacon.build(p, 7)
        val fc = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
        assertEquals(0x1800, fc and 0x3800) // 2 MHz primary in a 4 MHz BSS
        // compatibility element body: capability info (2 bytes), then the beacon interval
        assertEquals(500, (b[HEADER + 2].toInt() and 0xFF) or ((b[HEADER + 3].toInt() and 0xFF) shl 8))
        val op = S1gFrames.ies(b, MeshBeacon.HEADER_SIZE).first { it.first == 232 }.second
        assertContentEquals(hex("06032a28c4cc"), op)
    }

    private companion object { const val HEADER = MeshBeacon.HEADER_SIZE + 2 } // header + the first element's id/length
}
