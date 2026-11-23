// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.mesh.MpmFrames
import com.openmanet.halow.core.s1g.S1gOperatingChannel
import com.openmanet.halow.core.s1g.S1gOperation
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpmFramesTest {
    private val da = hex("ec b5 0a ff 8c 22".replace(" ", ""))
    private val sa = hex("0cbf74002be6")
    private val s1gCaps = TestProfiles.hd01CapsBytes
    private val s1gOp = S1gOperation.of(S1gOperatingChannel.create("US", 46, 2, 1, 0)).toBytes()
    private val ampeTail = ByteArray(40) { (0xA0 + it).toByte() } // stands in for the AMPE ciphertext

    private fun ie(id: Int, vararg body: Int) = byteArrayOf(id.toByte(), body.size.toByte()) + ByteArray(body.size) { body[it].toByte() }
    private fun ieN(id: Int, n: Int, fill: Int = 0x11) = byteArrayOf(id.toByte(), n.toByte()) + ByteArray(n) { fill.toByte() }

    private fun header(subtypeAction: Boolean = true, protectedFrame: Boolean = false): ByteArray {
        val fc = 0x00D0 or (if (protectedFrame) 0x4000 else 0)
        return byteArrayOf(fc.toByte(), (fc shr 8).toByte(), 0, 0) + da + sa + da + byteArrayOf(0, 0)
    }

    /** What wpa_supplicant builds for Peering Open: rates, mesh ID, mesh config, MPM, HT, then MIC and the AMPE tail. */
    private fun open11n(): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(header()); o.write(byteArrayOf(15, 1, 0x10, 0x00)) // category, action, capability 0x0010
        o.write(ie(1, 0x8c, 0x12, 0x98, 0x24, 0xb0, 0x48, 0x60, 0x6c)) // supported rates
        o.write(ieN(114, 9, 'o'.code)) // mesh ID
        o.write(ieN(113, 7, 1)) // mesh configuration
        o.write(ieN(117, 20, 7)) // mesh peering management
        o.write(ieN(45, 26)); o.write(ieN(61, 22)) // HT capabilities / operation
        o.write(ieN(140, 16, 0xEE)) // MIC
        o.write(ampeTail)
        return o.toByteArray()
    }

    private fun idsOf(frame: ByteArray, from: Int): List<Int> {
        val ids = ArrayList<Int>(); var o = from
        while (o + 2 <= frame.size) {
            val id = frame[o].toInt() and 0xFF; ids += id
            o += 2 + (frame[o + 1].toInt() and 0xFF)
            if (id == 140) break
        }
        return ids
    }

    @Test
    fun `an Open frame goes out in S1G form without rates and HT and with our S1G elements`() {
        val s1g = assertNotNull(MpmFrames.toS1g(open11n(), s1gCaps, s1gOp))
        // header and fixed fields are untouched
        assertContentEquals(open11n().copyOfRange(0, 28), s1g.copyOfRange(0, 28))
        // Linux order: S1G capabilities, S1G operation, mesh ID, mesh configuration, MPM, MIC; nothing else
        assertEquals(listOf(217, 232, 114, 113, 117, 140), idsOf(s1g, 28))
        assertContentEquals(byteArrayOf(217.toByte(), 15) + s1gCaps, s1g.copyOfRange(28, 28 + 17))
        assertContentEquals(byteArrayOf(232.toByte(), 6) + s1gOp, s1g.copyOfRange(45, 45 + 8))
        // the AMPE ciphertext is carried verbatim at the end
        assertContentEquals(ampeTail, s1g.copyOfRange(s1g.size - ampeTail.size, s1g.size))
    }

    @Test
    fun `received peering frames are rebuilt so the authenticated prefix matches what the sender signed`() {
        val sent = open11n()
        val onAir = assertNotNull(MpmFrames.toS1g(sent, s1gCaps, s1gOp))
        val seen = assertNotNull(MpmFrames.toDot11(onAir))
        // AMPE's AAD is the first six body bytes: category, action, capability, then the id and length of the first element
        assertContentEquals(MpmFrames.aadPrefix(sent), MpmFrames.aadPrefix(seen))
        assertContentEquals(hex("0f01" + "1000" + "0108"), MpmFrames.aadPrefix(seen))
        // first element is the synthetic rates, then everything else ascending, MIC last, tail untouched
        assertContentEquals(MpmFrames.SYNTHETIC_RATES, seen.copyOfRange(28, 38))
        assertEquals(listOf(1, 113, 114, 117, 232, 140), idsOf(seen, 28)) // 232 is kept as Linux keeps it
        assertContentEquals(ampeTail, seen.copyOfRange(seen.size - ampeTail.size, seen.size))
    }

    @Test
    fun `the synthetic rates element is the one Linux builds`() {
        assertContentEquals(hex("0108" + "02040b8c1698" + "24b0"), MpmFrames.SYNTHETIC_RATES)
    }

    @Test
    fun `a Confirm frame carries the association id before its elements`() {
        val o = ByteArrayOutputStream()
        o.write(header()); o.write(byteArrayOf(15, 2, 0x10, 0x00, 0x05, 0x00)) // capability, AID 5
        o.write(ie(1, 0x8c, 0x12, 0x98, 0x24, 0xb0, 0x48, 0x60, 0x6c)); o.write(ieN(117, 20, 7)); o.write(ieN(140, 16, 0xEE)); o.write(ampeTail)
        val confirm = o.toByteArray()
        val s1g = assertNotNull(MpmFrames.toS1g(confirm, s1gCaps, s1gOp))
        assertContentEquals(confirm.copyOfRange(0, 30), s1g.copyOfRange(0, 30)) // including the AID
        assertEquals(listOf(217, 232, 117, 140), idsOf(s1g, 30))
        val back = assertNotNull(MpmFrames.toDot11(s1g))
        assertContentEquals(confirm.copyOfRange(24, 30), back.copyOfRange(24, 30))
    }

    @Test
    fun `an open mesh has no MIC and no tail`() {
        val o = ByteArrayOutputStream()
        o.write(header()); o.write(byteArrayOf(15, 1, 0x00, 0x00)); o.write(ieN(114, 4, 'm'.code)); o.write(ieN(117, 4, 1))
        val s1g = assertNotNull(MpmFrames.toS1g(o.toByteArray(), s1gCaps, s1gOp))
        assertEquals(listOf(217, 232, 114, 117), idsOf(s1g, 28))
        assertEquals(s1g.size, 28 + 17 + 8 + 6 + 6)
    }

    @Test
    fun `close frames, protected frames and other actions are left alone`() {
        val close = header() + byteArrayOf(15, 3, 0x1a, 0x00)
        assertNull(MpmFrames.toS1g(close, s1gCaps, s1gOp)); assertNull(MpmFrames.toDot11(close))
        val prot = header(protectedFrame = true) + byteArrayOf(15, 1, 0, 0)
        assertNull(MpmFrames.toS1g(prot, s1gCaps, s1gOp))
        val other = header() + byteArrayOf(13, 1, 0, 0) // a different category
        assertNull(MpmFrames.toS1g(other, s1gCaps, s1gOp))
        val auth = byteArrayOf(0xb0.toByte(), 0) + header().copyOfRange(2, 24) + byteArrayOf(3, 0, 1, 0, 0, 0)
        assertNull(MpmFrames.toS1g(auth, s1gCaps, s1gOp))
        assertTrue(!MpmFrames.isConvertible(ByteArray(10)))
    }

    @Test
    fun `truncated or overrunning elements are rejected rather than mangled`() {
        val bad = header() + byteArrayOf(15, 1, 0x10, 0x00) + byteArrayOf(114, 30, 1, 2, 3) // claims 30, has 3
        assertNull(MpmFrames.toS1g(bad, s1gCaps, s1gOp)); assertNull(MpmFrames.toDot11(bad))
        assertNull(MpmFrames.toDot11(header() + byteArrayOf(15, 1, 0x10))) // short fixed fields
    }
}
