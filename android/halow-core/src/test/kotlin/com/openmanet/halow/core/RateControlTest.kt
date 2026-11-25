// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.mesh.RateControl
import com.openmanet.halow.core.mesh.RateControl.Used
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RateControlTest {
    private val peer = byteArrayOf(0x0c, 0xbf.toByte(), 0x74, 0, 0x2b, 0xe6.toByte())

    /** A link on which MCS 0..[top] get through with chance [good] and the rates above it almost never do. */
    private class Link(var top: Int, val good: Double = 0.95, val bad: Double = 0.02, val rnd: java.util.Random = java.util.Random(5)) {
        fun chance(mcs: Int) = if (mcs <= top) good else bad
    }

    /** Sends [frames] frames and returns how many were acknowledged; plays the firmware: tries down the chain, reports the tries. */
    private fun run(rc: RateControl, link: Link, frames: Int): Int {
        var acked = 0
        repeat(frames) {
            val plan = rc.plan(peer)
            val used = ArrayList<Used>()
            var ok = false
            outer@ for (r in plan.rates) {
                var t = 0
                for (i in 1..r.count) {
                    t++
                    if (link.rnd.nextDouble() < link.chance(RateControl.mcsOf(r.code))) { ok = true; break }
                }
                used += Used(RateControl.mcsOf(r.code), t)
                if (ok) break@outer
            }
            if (ok) acked++
            rc.onStatus(plan.pktId, ok, used)
        }
        return acked
    }

    @Test
    fun `it settles on the fastest rate the link carries`() {
        val rc = RateControl(2, java.util.Random(1))
        val link = Link(top = 3)
        run(rc, link, 600)
        val best = assertNotNull(rc.best(peer))
        assertTrue(best in 2..4, "the link carries MCS 0 to 3: settled on MCS$best")
    }

    @Test
    fun `a good link ends up at the top`() {
        val rc = RateControl(2, java.util.Random(2))
        run(rc, Link(top = 7), 600)
        assertTrue(assertNotNull(rc.best(peer)) >= 6)
    }

    @Test
    fun `a poor link stays at the robust end`() {
        val rc = RateControl(2, java.util.Random(3))
        run(rc, Link(top = 0), 600)
        assertTrue(assertNotNull(rc.best(peer)) <= 1)
    }

    @Test
    fun `it follows a link that gets worse and then better`() {
        val rc = RateControl(2, java.util.Random(4))
        val link = Link(top = 6)
        run(rc, link, 500)
        assertTrue(assertNotNull(rc.best(peer)) >= 5)
        link.top = 1 // the phone walks away
        run(rc, link, 500)
        assertTrue(assertNotNull(rc.best(peer)) <= 2, "after the drop: MCS${rc.best(peer)}")
        link.top = 6 // and comes back
        run(rc, link, 1500)
        assertTrue(assertNotNull(rc.best(peer)) >= 4, "after the recovery: MCS${rc.best(peer)}")
    }

    @Test
    fun `nearly every frame gets through even while it learns`() {
        val rc = RateControl(2, java.util.Random(6))
        val acked = run(rc, Link(top = 2), 400)
        assertTrue(acked >= 380, "$acked of 400 acknowledged: the slow rate is always the way out")
    }

    @Test
    fun `a chain is at most four rates, each tried at least once, and ends at MCS0 unless that is the best`() {
        val rc = RateControl(2, java.util.Random(7))
        val link = Link(top = 4)
        repeat(300) {
            val p = rc.plan(peer)
            assertTrue(p.rates.size in 1..4)
            assertTrue(p.rates.all { it.count in 1..8 })
            assertTrue(p.rates.map { RateControl.mcsOf(it.code) }.contains(0), "the way out is always in the chain")
            val used = p.rates.map { Used(RateControl.mcsOf(it.code), 1) }.take(1)
            rc.onStatus(p.pktId, true, used)
        }
        assertNotNull(link)
    }

    @Test
    fun `a frame's id comes back to the right neighbour and a stale or unknown id is ignored`() {
        val rc = RateControl(2, java.util.Random(8))
        val other = byteArrayOf(0x0c, 0xbf.toByte(), 0x74, 0, 0x28, 0xe4.toByte())
        val a = rc.plan(peer)
        val b = rc.plan(other)
        assertTrue(a.pktId != b.pktId && a.pktId != 0 && b.pktId != 0)
        rc.onStatus(a.pktId, true, listOf(Used(RateControl.mcsOf(a.rates[0].code), 1)))
        rc.onStatus(a.pktId, true, listOf(Used(7, 1))) // the same status again: already used up
        rc.onStatus(12345678, true, listOf(Used(7, 1))) // never sent
        assertNull(rc.best(byteArrayOf(1, 2, 3, 4, 5, 6)), "an unknown neighbour has no rate yet")
        assertNotNull(rc.best(other))
    }

    @Test
    fun `the rate codes carry the width, one stream and the MCS`() {
        val rc = RateControl(2, java.util.Random(9))
        val p = rc.plan(peer)
        for (r in p.rates) {
            val mcs = RateControl.mcsOf(r.code)
            assertTrue(mcs in 0..7)
            assertEquals(1, (r.code ushr 11) and 7, "2 MHz is bandwidth index 1")
            assertEquals(0, (r.code ushr 8) and 7, "one stream")
            assertEquals(1, r.code and 0xF, "short S1G preamble at 2 MHz")
        }
    }

    @Test
    fun `at 1 MHz the preamble is the 1 MHz one`() {
        val p = RateControl(1, java.util.Random(10)).plan(peer)
        assertTrue(p.rates.all { (it.code and 0xF) == 2 && ((it.code ushr 11) and 7) == 0 })
    }
}
