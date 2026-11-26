// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.profile.NetworkShare
import com.openmanet.halow.core.profile.NetworkShare.Result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetworkShareTest {
    private fun network(r: Result) = assertIs<Result.Network>(r)
    private fun invalid(r: Result) = assertIs<Result.Invalid>(r).reason

    @Test
    fun `the US preset is a profile that validates and is the fleet's channel`() {
        val p = NetworkShare.usPreset()
        assertTrue(p.validate().isEmpty(), "${p.validate()}")
        assertEquals("US", p.country); assertEquals(46, p.channel); assertEquals(2, p.opBwMhz); assertEquals("openmanet", p.meshId)
        assertNull(p.txPowerDbm, "power is chosen per phone, never preset")
    }

    @Test
    fun `a network goes through a link and comes back the same`() {
        val p = NetworkShare.usPreset().copy(name = "Field net")
        val link = NetworkShare.encode(p, "correct horse")
        val back = network(NetworkShare.decode(link))
        assertEquals("Field net", back.profile.name); assertEquals("openmanet", back.profile.meshId)
        assertEquals("correct horse", back.password); assertEquals("US", back.profile.country)
        assertEquals(46, back.profile.channel); assertEquals(2, back.profile.opBwMhz)
        assertEquals(1, back.profile.primBwMhz); assertEquals(0, back.profile.prim1MhzIdx); assertEquals(-100, back.profile.meshRssiThreshold)
        assertNotEquals(p.id, back.profile.id, "the other phone gets its own profile id")
    }

    @Test
    fun `characters that are special in a link survive`() {
        val p = NetworkShare.usPreset().copy(name = "Büro & Co = 100%", meshId = "my mesh+net")
        val pw = "p@ss w0rd&x=1?#%+/é"
        val back = network(NetworkShare.decode(NetworkShare.encode(p, pw)))
        assertEquals("Büro & Co = 100%", back.profile.name); assertEquals("my mesh+net", back.profile.meshId); assertEquals(pw, back.password)
    }

    @Test
    fun `phone specific settings are not shared`() {
        val p = NetworkShare.usPreset().copy(txPowerDbm = 12)
        val link = NetworkShare.encode(p, "12345678")
        assertTrue("12" !in link.substringAfter("pw=").substringAfter("&", ""), link)
        assertNull(network(NetworkShare.decode(link)).profile.txPowerDbm)
    }

    @Test
    fun `a link is short enough for a QR code`() {
        assertTrue(NetworkShare.encode(NetworkShare.usPreset(), "a".repeat(63)).length < 300)
    }

    @Test
    fun `other text is not ours and our link with problems says what is wrong`() {
        assertIs<Result.NotOurs>(NetworkShare.decode("https://example.com/join?n=x"))
        assertIs<Result.NotOurs>(NetworkShare.decode("hello"))
        assertIs<Result.NotOurs>(NetworkShare.decode("openroute://other?v=1"))
        assertIs<Result.NotOurs>(NetworkShare.decode(""))
        val ok = NetworkShare.encode(NetworkShare.usPreset(), "12345678")
        assertTrue("newer version" in invalid(NetworkShare.decode(ok.replace("v=1", "v=9"))).lowercase())
        assertTrue("version" in invalid(NetworkShare.decode(ok.replace("v=1&", ""))).lowercase(), "no version at all")
        assertTrue("password" in invalid(NetworkShare.decode(ok.replace("pw=12345678", "pw=short"))).lowercase())
        assertTrue("password" in invalid(NetworkShare.decode(ok.replace("&pw=12345678", ""))).lowercase())
        assertTrue("cannot be used" in invalid(NetworkShare.decode(ok.replace("ch=46", "ch=999"))), "a channel the country does not have")
        assertTrue("channel" in invalid(NetworkShare.decode(ok.replace("&ch=46", ""))).lowercase(), "no channel at all")
        assertTrue("damaged" in invalid(NetworkShare.decode(ok + "&oops")).lowercase())
        assertTrue("damaged" in invalid(NetworkShare.decode(ok + "&v=1")).lowercase(), "a repeated field")
        assertTrue("damaged" in invalid(NetworkShare.decode("openroute://join?v=1&n=%ZZ")).lowercase())
        assertTrue("long" in invalid(NetworkShare.decode(ok + "&x=" + "a".repeat(2000))).lowercase())
    }

    @Test
    fun `whitespace around a pasted link is ignored and the scheme is not case sensitive`() {
        val ok = NetworkShare.encode(NetworkShare.usPreset(), "12345678")
        network(NetworkShare.decode("  \n$ok\n"))
        network(NetworkShare.decode("OpenRoute://JOIN?" + ok.substringAfter("?")))
    }

    @Test
    fun `random junk never throws`() {
        val rnd = java.util.Random(5)
        val ok = NetworkShare.encode(NetworkShare.usPreset(), "12345678")
        repeat(20_000) {
            val s = ok.toCharArray().also { c -> repeat(1 + rnd.nextInt(4)) { c[rnd.nextInt(c.size)] = (32 + rnd.nextInt(95)).toChar() } }
            NetworkShare.decode(String(s))
            NetworkShare.decode(String(CharArray(rnd.nextInt(80)) { (rnd.nextInt(128)).toChar() }))
        }
    }
}
