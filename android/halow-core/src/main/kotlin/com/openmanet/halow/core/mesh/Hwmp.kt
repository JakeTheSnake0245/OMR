// SPDX-License-Identifier: GPL-2.0-or-later
//
// The one piece of HWMP (IEEE 802.11-2020 14.10) a single-hop leaf needs: answering a Path Request that names us as the
// target with a Path Reply. Linux's mac80211 mesh on the other side keeps unicast frames queued until it has an active
// path to the destination, so without this a neighbour's unicast traffic to us waits behind its own path discovery.
// Element layouts: 9.4.2.113 (PREQ) and 9.4.2.114 (PREP); behaviour follows mac80211 mesh_hwmp.c
// (hwmp_preq_frame_process, mesh_path_sel_frame_tx). All multi-byte fields are little endian.
package com.openmanet.halow.core.mesh

object Hwmp {
    const val CATEGORY_MESH = 13
    const val ACTION_PATH_SELECTION = 1

    const val EID_PREQ = 130
    const val EID_PREP = 131

    /** dot11MeshTTL's default, which mac80211 uses for the elements it originates. */
    const val DEFAULT_TTL = 31

    private const val FLAG_ADDRESS_EXTENSION = 0x40
    private const val PREQ_TARGET_LEN = 11

    class Target(val flags: Int, val addr: ByteArray, val sn: Long) {
        val targetOnly: Boolean get() = flags and 1 != 0
    }

    class Preq(
        val flags: Int,
        val hopCount: Int,
        val ttl: Int,
        val id: Long,
        val orig: ByteArray,
        val origSn: Long,
        val lifetime: Long,
        val metric: Long,
        val targets: List<Target>,
    )

    /** The (element id, value) pairs of a Mesh Path Selection action body, which starts at the category byte. */
    fun elements(body: ByteArray): List<Pair<Int, ByteArray>> {
        if (body.size < 2 || u8(body, 0) != CATEGORY_MESH || u8(body, 1) != ACTION_PATH_SELECTION) return emptyList()
        val out = ArrayList<Pair<Int, ByteArray>>()
        var o = 2
        while (o + 2 <= body.size) {
            val len = u8(body, o + 1)
            if (o + 2 + len > body.size) break
            out += u8(body, o) to body.copyOfRange(o + 2, o + 2 + len)
            o += 2 + len
        }
        return out
    }

    fun parsePreq(v: ByteArray): Preq? {
        if (v.size < 17) return null
        var o = 17
        if (u8(v, 0) and FLAG_ADDRESS_EXTENSION != 0) o += 6 // originator external address
        if (v.size < o + 9) return null
        val count = u8(v, o + 8)
        val first = o + 9
        if (v.size < first + count * PREQ_TARGET_LEN) return null
        val targets = (0 until count).map {
            val t = first + it * PREQ_TARGET_LEN
            Target(u8(v, t), v.copyOfRange(t + 1, t + 7), u32(v, t + 7))
        }
        return Preq(
            flags = u8(v, 0), hopCount = u8(v, 1), ttl = u8(v, 2), id = u32(v, 3),
            orig = v.copyOfRange(7, 13), origSn = u32(v, 13), lifetime = u32(v, o), metric = u32(v, o + 4), targets = targets,
        )
    }

    /**
     * The body of the action frame carrying a Path Reply from [target] (ourselves) to [orig], the originator of the
     * request: flags 0, no hops taken, [metric] 0 as the target always reports, the lifetime the request asked for.
     */
    fun prepBody(
        target: ByteArray,
        targetSn: Long,
        lifetime: Long,
        metric: Long,
        orig: ByteArray,
        origSn: Long,
        ttl: Int = DEFAULT_TTL,
    ): ByteArray {
        val b = java.io.ByteArrayOutputStream(33)
        b.write(CATEGORY_MESH); b.write(ACTION_PATH_SELECTION)
        b.write(EID_PREP); b.write(31)
        b.write(0) // flags
        b.write(0) // hop count
        b.write(ttl)
        b.write(target.also { require(it.size == 6) })
        le32(b, targetSn)
        le32(b, lifetime)
        le32(b, metric)
        b.write(orig.also { require(it.size == 6) })
        le32(b, origSn)
        return b.toByteArray()
    }

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF

    private fun u32(b: ByteArray, o: Int): Long =
        u8(b, o).toLong() or (u8(b, o + 1).toLong() shl 8) or (u8(b, o + 2).toLong() shl 16) or (u8(b, o + 3).toLong() shl 24)

    private fun le32(out: java.io.ByteArrayOutputStream, v: Long) {
        for (i in 0 until 4) out.write((v shr (8 * i)).toInt() and 0xFF)
    }
}
