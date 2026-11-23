// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.crypto.AesCcm
import com.openmanet.halow.core.mesh.Ccmp
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Known answers: the IEEE Std 802.11-2012 M.6.4 vector (inputs as in wpa_supplicant's wlantest/test_vectors.c), and
 * values computed with an independent AES-CCM (Python `cryptography`) for a QoS group frame shaped like the ones
 * the HT-HD01 sends.
 */
class CcmpTest {
    private val tk = hex("c97c1f67ce371185514a8a19f2bdd52f")
    private val m64Header = hex("0848c32c0fd2e128a57c5030f1844408abaea5b8fcba8033")
    private val m64Plain = hex("f8ba1a55d02f85ae967bb62fb6cda8eb7e78a050")

    // M.6.4: A2 = 50:30:f1:84:44:08, PN = B5 03 97 76 E7 0C (most significant first)
    private val m64Pn = 0xB5039776E70CL

    @Test
    fun `the AES-CCM primitive reproduces the IEEE M64 sealed payload`() {
        val nonce = hex("005030f1844408b5039776e70c")
        val aad = hex("08400fd2e128a57c5030f1844408abaea5b8fcba0000")
        val sealed = AesCcm.seal(tk, nonce, aad, m64Plain)
        assertContentEquals(hex("f3d0a2fe9a3dbf2342a643e43246e80c3c04d0197845ce0b16f97623"), sealed)
        assertContentEquals(m64Plain, AesCcm.open(tk, nonce, aad, sealed))
    }

    @Test
    fun `a frame is protected exactly as in the IEEE M64 vector`() {
        val enc = Ccmp.encrypt(tk, m64Header, m64Plain, m64Pn, keyId = 0)
        assertEquals(24 + 8 + 20 + 8, enc.size)
        assertContentEquals(m64Header, enc.copyOf(24)) // the header already carried the protected bit
        assertContentEquals(hex("0ce70020769703b5"), enc.copyOfRange(24, 32)) // CCMP header
        assertContentEquals(hex("f3d0a2fe9a3dbf2342a643e43246e80c3c04d0197845ce0b16f97623"), enc.copyOfRange(32, enc.size))
    }

    @Test
    fun `decryption inverts it and reports the PN and key id`() {
        val enc = Ccmp.encrypt(tk, m64Header, m64Plain, m64Pn, keyId = 2)
        val d = assertNotNull(Ccmp.decrypt(tk, enc))
        assertContentEquals(m64Plain, d.body)
        assertEquals(m64Pn, d.pn)
        assertEquals(2, d.keyId)
        assertEquals(m64Pn to 2, Ccmp.peek(enc))
    }

    /** What the HD01 sends: QoS data, FromDS, group addressed, mesh control present, 6-byte-PN 0x47ae, key id 1. */
    private val qosHeader =
        hex("8842" + "0000" + "ffffffffffff" + "ecb50aff8c22" + "ecb50aff8c22" + "30bf" + "2001")

    @Test
    fun `a QoS group frame matches the independently computed ciphertext`() {
        val key = ByteArray(16) { it.toByte() }
        val plain = ByteArray(34) { (0x40 + it).toByte() }
        val enc = Ccmp.encrypt(key, qosHeader, plain, 0x47ae, keyId = 1)
        assertContentEquals(hex("ae47006000000000"), enc.copyOfRange(26, 34)) // PN0 PN1 rsvd (id 1 | ExtIV) PN2..PN5
        assertContentEquals(
            hex("9a3048a7d4d6dc4c5ac723639fe26ed5aa65708b0ccaa8b4165b43b3ea7608961ad873c530b756ba0a96"),
            enc.copyOfRange(34, enc.size),
        )
        assertEquals(76, enc.size) // as long as the frames seen on the air
        val d = assertNotNull(Ccmp.decrypt(key, enc))
        assertContentEquals(plain, d.body)
    }

    @Test
    fun `the retry, power management and more data bits do not affect the MIC`() {
        val key = ByteArray(16) { it.toByte() }
        val enc = Ccmp.encrypt(key, qosHeader, ByteArray(10), 5, 1)
        val flipped = enc.copyOf()
        flipped[1] = (flipped[1].toInt() or 0x08 or 0x10 or 0x20).toByte() // retry, PM, more data
        flipped[22] = (flipped[22].toInt() xor 0xF0).toByte() // sequence number is not covered
        assertNotNull(Ccmp.decrypt(key, flipped))
    }

    @Test
    fun `tampering with the header, the PN, the body or the key is detected`() {
        val key = ByteArray(16) { it.toByte() }
        val enc = Ccmp.encrypt(key, qosHeader, ByteArray(20) { it.toByte() }, 9, 1)
        for (i in listOf(4, 10, 16, 22 /* fragment bits */, 24 /* QoS control */, 26 /* PN0 */, 40, enc.size - 1)) {
            val bad = enc.copyOf()
            bad[i] = (bad[i].toInt() xor if (i == 22 || i == 24) 0x01 else 0x40).toByte()
            assertNull(Ccmp.decrypt(key, bad), "byte $i")
        }
        assertNull(Ccmp.decrypt(ByteArray(16) { 1 }, enc))
    }

    @Test
    fun `four-address frames cover the fourth address and read QoS control after it`() {
        val key = ByteArray(16) { 7 }
        val hdr = hex("8843" + "0000" + "0cbf74002be6" + "ecb50aff8c22" + "0cbf74002be6" + "1234" + "ecb50aff8c22" + "0700")
        assertEquals(32, Ccmp.macHeaderLen(hdr + ByteArray(40)))
        val enc = Ccmp.encrypt(key, hdr, ByteArray(15) { 3 }, 77, 0)
        assertNotNull(Ccmp.decrypt(key, enc))
        val bad = enc.copyOf(); bad[24] = (bad[24].toInt() xor 1).toByte() // A4
        assertNull(Ccmp.decrypt(key, bad))
        val tid = enc.copyOf(); tid[30] = 0x03 // TID is part of the nonce and AAD
        assertNull(Ccmp.decrypt(key, tid))
    }

    @Test
    fun `things that are not decryptable are refused rather than crash`() {
        val key = ByteArray(16)
        assertNull(Ccmp.decrypt(key, ByteArray(10)))
        assertNull(Ccmp.decrypt(key, qosHeader + ByteArray(5))) // too short for a CCMP header and MIC
        val clear = qosHeader.copyOf().also { it[1] = 0x02 } // not protected
        assertNull(Ccmp.decrypt(key, clear + ByteArray(40)))
        assertNull(Ccmp.peek(qosHeader + ByteArray(40))) // no ExtIV bit
        assertEquals(-1, Ccmp.macHeaderLen(hex("c400") + ByteArray(30))) // control frame
    }

    @Test
    fun `protected management frames have a plain 24 byte header and the management nonce flag`() {
        assertEquals(24, Ccmp.macHeaderLen(hex("d040") + ByteArray(30)))
        assertEquals(28, Ccmp.macHeaderLen(hex("d0c0") + ByteArray(30))) // with an HT control field

        val key = ByteArray(16) { it.toByte() }
        val header = hex("d0000000") + hex("0cbf74002be6") + hex("ecb50aff8c22") + hex("ecb50aff8c22") + hex("1230")
        val body = hex("0d0100") + ByteArray(20) { (it * 3).toByte() }
        val frame = Ccmp.encrypt(key, header, body, 0x0102030405L, 0)
        assertEquals(header.size + Ccmp.OVERHEAD + body.size, frame.size)
        val d = assertNotNull(Ccmp.decrypt(key, frame))
        assertContentEquals(body, d.body)
        assertEquals(0x0102030405L, d.pn)
        val (_, nonce) = Ccmp.aadAndNonce(frame, d.pn)
        assertEquals(0x10, nonce[0].toInt()) // management flag, priority 0

        frame[header.size + Ccmp.HEADER_LEN + 2] = (frame[header.size + Ccmp.HEADER_LEN + 2].toInt() xor 1).toByte()
        assertNull(Ccmp.decrypt(key, frame))
    }
}
