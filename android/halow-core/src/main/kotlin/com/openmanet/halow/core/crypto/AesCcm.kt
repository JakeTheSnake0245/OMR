// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.crypto

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * AES-CCM as IEEE 802.11 uses it (RFC 3610 with M = 8 and L = 2): a 13-byte nonce, an 8-byte MIC, messages up to 64 KiB.
 *
 * Built on AES-ECB because neither the JVM's nor Android's default providers offer CCM. Frames are small and arrive at
 * tens per second, so a straightforward implementation is plenty.
 */
object AesCcm {
    const val NONCE_LEN = 13
    const val MIC_LEN = 8
    private const val BLOCK = 16

    /** Ciphertext followed by the 8-byte MIC. */
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        require(nonce.size == NONCE_LEN) { "CCM nonce must be 13 bytes" }
        require(plain.size <= 0xFFFF && aad.size < 0xFF00) { "message too long for CCM with L=2" }
        val aes = ecb(key)
        val mac = cbcMac(aes, nonce, aad, plain)
        val s0 = aes.doFinal(counterBlock(nonce, 0))
        val out = ByteArray(plain.size + MIC_LEN)
        ctr(aes, nonce, plain, out)
        for (i in 0 until MIC_LEN) out[plain.size + i] = (mac[i].toInt() xor s0[i].toInt()).toByte()
        return out
    }

    /** The plaintext, or null if the MIC does not verify. */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        require(nonce.size == NONCE_LEN) { "CCM nonce must be 13 bytes" }
        if (sealed.size < MIC_LEN) return null
        val n = sealed.size - MIC_LEN
        if (n > 0xFFFF || aad.size >= 0xFF00) return null
        val aes = ecb(key)
        val plain = ByteArray(n)
        ctr(aes, nonce, sealed.copyOf(n), plain)
        val mac = cbcMac(aes, nonce, aad, plain)
        val s0 = aes.doFinal(counterBlock(nonce, 0))
        var diff = 0
        for (i in 0 until MIC_LEN) diff = diff or ((mac[i].toInt() xor s0[i].toInt()) xor sealed[n + i].toInt())
        return if (diff and 0xFF == 0) plain else null
    }

    private fun ecb(key: ByteArray): Cipher =
        Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }

    /** Flags byte for the counter blocks: L - 1. */
    private const val CTR_FLAGS = 1

    private fun counterBlock(nonce: ByteArray, counter: Int): ByteArray {
        val a = ByteArray(BLOCK)
        a[0] = CTR_FLAGS.toByte()
        nonce.copyInto(a, 1)
        a[14] = (counter shr 8).toByte()
        a[15] = counter.toByte()
        return a
    }

    /** XOR [input] with the CTR keystream (blocks 1, 2, ...) into [out]. */
    private fun ctr(aes: Cipher, nonce: ByteArray, input: ByteArray, out: ByteArray) {
        var off = 0
        var block = 1
        while (off < input.size) {
            val s = aes.doFinal(counterBlock(nonce, block++))
            val n = minOf(BLOCK, input.size - off)
            for (i in 0 until n) out[off + i] = (input[off + i].toInt() xor s[i].toInt()).toByte()
            off += n
        }
    }

    private fun cbcMac(aes: Cipher, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val b0 = ByteArray(BLOCK)
        b0[0] = ((if (aad.isNotEmpty()) 0x40 else 0) or (((MIC_LEN - 2) / 2) shl 3) or CTR_FLAGS).toByte()
        nonce.copyInto(b0, 1)
        b0[14] = (plain.size shr 8).toByte()
        b0[15] = plain.size.toByte()
        var x = aes.doFinal(b0)
        if (aad.isNotEmpty()) {
            val enc = ByteArray(2 + aad.size)
            enc[0] = (aad.size shr 8).toByte()
            enc[1] = aad.size.toByte()
            aad.copyInto(enc, 2)
            x = absorb(aes, x, enc)
        }
        if (plain.isNotEmpty()) x = absorb(aes, x, plain)
        return x
    }

    /** CBC-MAC over [data] zero-padded to whole blocks. */
    private fun absorb(aes: Cipher, start: ByteArray, data: ByteArray): ByteArray {
        var x = start
        var off = 0
        while (off < data.size) {
            val blk = ByteArray(BLOCK)
            val n = minOf(BLOCK, data.size - off)
            for (i in 0 until n) blk[i] = data[off + i]
            for (i in 0 until BLOCK) blk[i] = (blk[i].toInt() xor x[i].toInt()).toByte()
            x = aes.doFinal(blk)
            off += BLOCK
        }
        return x
    }
}
