// SPDX-License-Identifier: GPL-2.0-or-later
//
// CCMP protection of 802.11 frames (IEEE 802.11-2020 12.5.3) for the host-crypto mode the chip is started in
// (crypto_in_host = 1): the firmware moves frames as they are, so encryption, decryption and replay protection are ours.
// The additional authenticated data and nonce follow wpa_supplicant's wlantest/ccmp.c (ccmp_aad_nonce), which the
// IEEE M.6.4 vector in the tests anchors.
package com.openmanet.halow.core.mesh

import com.openmanet.halow.core.crypto.AesCcm

object Ccmp {
    const val HEADER_LEN = 8
    const val MIC_LEN = AesCcm.MIC_LEN
    const val OVERHEAD = HEADER_LEN + MIC_LEN
    const val MAX_PN = (1L shl 48) - 1

    private const val FC_TODS = 0x0100
    private const val FC_FROMDS = 0x0200
    private const val FC_RETRY = 0x0800
    private const val FC_PWRMGT = 0x1000
    private const val FC_MOREDATA = 0x2000
    const val FC_PROTECTED = 0x4000
    private const val FC_ORDER = 0x8000 // HTC bit in QoS data frames

    /** A frame that decrypted and verified: its MAC header (still marked protected), the plain body, the PN used. */
    class Decrypted(val header: ByteArray, val body: ByteArray, val pn: Long, val keyId: Int)

    private fun fc(f: ByteArray) = (f[0].toInt() and 0xFF) or ((f[1].toInt() and 0xFF) shl 8)

    /**
     * Length of the MAC header of a data or management frame: 24, +6 with four addresses, +2 QoS control, +4 HT
     * control (management frames carry only the HT control, signalled by the same bit).
     */
    fun macHeaderLen(f: ByteArray): Int {
        if (f.size < 24) return -1
        val c = fc(f)
        when ((c shr 2) and 3) {
            0 -> return if (c and FC_ORDER != 0) 28 else 24
            2 -> Unit
            else -> return -1
        }
        var n = 24
        if (c and (FC_TODS or FC_FROMDS) == (FC_TODS or FC_FROMDS)) n += 6
        if ((c shr 4) and 8 != 0) {
            n += 2
            if (c and FC_ORDER != 0) n += 4
        }
        return n
    }

    /** The PN and key id in a protected frame's CCMP header, or null if it has none (no ExtIV). */
    fun peek(f: ByteArray): Pair<Long, Int>? {
        val h = macHeaderLen(f)
        if (h < 0 || f.size < h + OVERHEAD) return null
        if (f[h + 3].toInt() and 0x20 == 0) return null
        return pnOf(f, h) to ((f[h + 3].toInt() and 0xFF) shr 6)
    }

    private fun pnOf(f: ByteArray, o: Int): Long =
        (f[o].toLong() and 0xFF) or ((f[o + 1].toLong() and 0xFF) shl 8) or
            ((f[o + 4].toLong() and 0xFF) shl 16) or ((f[o + 5].toLong() and 0xFF) shl 24) or
            ((f[o + 6].toLong() and 0xFF) shl 32) or ((f[o + 7].toLong() and 0xFF) shl 40)

    /** Verifies and decrypts a protected data frame with [tk], or returns null (bad MIC, no CCMP header, too short). */
    fun decrypt(tk: ByteArray, frame: ByteArray): Decrypted? {
        val h = macHeaderLen(frame)
        if (h < 0 || frame.size < h + OVERHEAD) return null
        if (fc(frame) and FC_PROTECTED == 0) return null
        val (pn, keyId) = peek(frame) ?: return null
        val (aad, nonce) = aadAndNonce(frame, pn)
        val sealed = frame.copyOfRange(h + HEADER_LEN, frame.size)
        val plain = AesCcm.open(tk, nonce, aad, sealed) ?: return null
        return Decrypted(frame.copyOf(h), plain, pn, keyId)
    }

    /** [header] is the MAC header as it will go out (the protected bit is set here); returns the complete frame. */
    fun encrypt(tk: ByteArray, header: ByteArray, body: ByteArray, pn: Long, keyId: Int): ByteArray {
        require(pn in 0..MAX_PN && keyId in 0..3) { "bad PN or key id" }
        val h = header.copyOf()
        val c = fc(h) or FC_PROTECTED
        h[0] = c.toByte(); h[1] = (c shr 8).toByte()
        val (aad, nonce) = aadAndNonce(h, pn)
        val sealed = AesCcm.seal(tk, nonce, aad, body)
        val out = ByteArray(h.size + HEADER_LEN + sealed.size)
        h.copyInto(out)
        out[h.size] = pn.toByte()
        out[h.size + 1] = (pn shr 8).toByte()
        out[h.size + 2] = 0
        out[h.size + 3] = (0x20 or (keyId shl 6)).toByte()
        out[h.size + 4] = (pn shr 16).toByte()
        out[h.size + 5] = (pn shr 24).toByte()
        out[h.size + 6] = (pn shr 32).toByte()
        out[h.size + 7] = (pn shr 40).toByte()
        sealed.copyInto(out, h.size + HEADER_LEN)
        return out
    }

    /** (additional authenticated data, nonce) for the data frame [f], of which only the MAC header is read. */
    internal fun aadAndNonce(f: ByteArray, pn: Long): Pair<ByteArray, ByteArray> {
        var c = fc(f)
        val type = (c shr 2) and 3
        val subtype = (c shr 4) and 0xF
        val addr4 = c and (FC_TODS or FC_FROMDS) == (FC_TODS or FC_FROMDS)
        var priority = 0
        var qos = false
        if (type == 2) {
            c = c and 0x0070.inv() // data frames: subtype bits 4-6 masked
            if (subtype and 8 != 0) {
                qos = true
                c = c and FC_ORDER.inv()
                priority = f[if (addr4) 30 else 24].toInt() and 0x0F
            }
        } else if (type == 0) {
            priority = 0x10 // management
        }
        c = (c and (FC_RETRY or FC_PWRMGT or FC_MOREDATA).inv()) or FC_PROTECTED

        val aad = java.io.ByteArrayOutputStream(30)
        aad.write(c and 0xFF); aad.write(c shr 8)
        aad.write(f, 4, 18) // A1, A2, A3
        aad.write(f[22].toInt() and 0x0F) // sequence control: fragment number only
        aad.write(0)
        if (addr4) aad.write(f, 24, 6)
        if (qos) {
            aad.write(f[if (addr4) 30 else 24].toInt() and 0x0F) // TID
            aad.write(0)
        }
        val nonce = ByteArray(AesCcm.NONCE_LEN)
        nonce[0] = priority.toByte()
        f.copyInto(nonce, 1, 10, 16) // A2
        for (i in 0 until 6) nonce[7 + i] = (pn shr (8 * (5 - i))).toByte() // PN5 .. PN0
        return aad.toByteArray() to nonce
    }
}
