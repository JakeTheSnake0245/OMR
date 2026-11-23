// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.mesh.Hwmp
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HwmpTest {
    private val hd01 = hex("ecb50aff8c22")
    private val us = hex("0cbf74002be6")

    /** A Path Request as an HD01 sent it on the air (decrypted), asking for a path to us. */
    private val realPreq = hex("0d01822500001f54010000ecb50aff8c225b010000bcbe00000000000001010cbf74002be600000000")

    @Test
    fun `a path request seen on the air parses`() {
        val (id, value) = Hwmp.elements(realPreq).single()
        assertEquals(Hwmp.EID_PREQ, id)
        val q = assertNotNull(Hwmp.parsePreq(value))
        assertEquals(0, q.hopCount)
        assertEquals(31, q.ttl)
        assertEquals(0x154L, q.id)
        assertContentEquals(hd01, q.orig)
        assertEquals(0x15bL, q.origSn)
        assertEquals(0xbebcL, q.lifetime)
        assertEquals(0L, q.metric)
        val t = q.targets.single()
        assertTrue(t.targetOnly)
        assertContentEquals(us, t.addr)
        assertEquals(0L, t.sn)
    }

    @Test
    fun `a path reply is laid out as the standard has it`() {
        val prep = Hwmp.prepBody(us, 3, 0xbebc, 0, hd01, 0x15b)
        assertEquals(2 + 2 + 31, prep.size)
        assertContentEquals(
            hex("0d01831f00001f") + us + hex("03000000") + hex("bcbe0000") + hex("00000000") + hd01 + hex("5b010000"),
            prep,
        )
        val (id, value) = Hwmp.elements(prep).single()
        assertEquals(Hwmp.EID_PREP, id)
        assertEquals(31, value.size)
    }

    @Test
    fun `an address extension shifts the fields behind it, and truncated elements are refused`() {
        val ext = realPreq.copyOfRange(4, realPreq.size)
        ext[0] = 0x40 // AE flag: six bytes of external originator address follow the originator sequence number
        val withExt = ext.copyOfRange(0, 17) + hex("0200000000aa") + ext.copyOfRange(17, ext.size)
        val q = assertNotNull(Hwmp.parsePreq(withExt))
        assertEquals(0xbebcL, q.lifetime)
        assertContentEquals(us, q.targets.single().addr)

        assertNull(Hwmp.parsePreq(ext.copyOfRange(0, ext.size - 1))) // target cut short
        assertNull(Hwmp.parsePreq(ext.copyOfRange(0, 10)))
        assertTrue(Hwmp.elements(realPreq.copyOfRange(0, 20)).isEmpty())
        assertTrue(Hwmp.elements(hex("0f01")).isEmpty()) // another action category
    }
}
