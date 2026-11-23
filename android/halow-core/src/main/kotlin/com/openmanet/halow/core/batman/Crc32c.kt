// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.batman

/**
 * CRC-32C (Castagnoli) as the Linux kernel's `crc32c(seed, data, len)` computes it: reflected, with *no* inversion of
 * the seed or the result. (The textbook CRC-32C is `~update(~0, data)`.) batman-adv's translation table checksums are
 * built from it, so the two ends must agree on this exact variant.
 */
object Crc32c {
    private val TABLE =
        IntArray(256) { n ->
            var c = n
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x82F63B78.toInt() else c ushr 1 }
            c
        }

    fun update(seed: Int, data: ByteArray, off: Int = 0, len: Int = data.size - off): Int {
        var c = seed
        for (i in off until off + len) c = TABLE[(c xor data[i].toInt()) and 0xFF] xor (c ushr 8)
        return c
    }
}
