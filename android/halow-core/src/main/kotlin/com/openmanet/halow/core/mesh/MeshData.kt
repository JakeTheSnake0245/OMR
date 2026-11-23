// SPDX-License-Identifier: GPL-2.0-or-later
//
// 802.11s mesh data frames (IEEE 802.11-2020 9.2.4.7.3 "Mesh Control", 9.3.2.1, as mac80211 builds them in
// net/mac80211/mesh.c ieee80211_new_mesh_header and tx.c ieee80211_build_hdr):
//
//   group addressed       ToDS=0 FromDS=1   A1 = DA (group)   A2 = TA   A3 = SA
//   individually addressed ToDS=1 FromDS=1  A1 = RA           A2 = TA   A3 = DA   A4 = SA
//   QoS control           TID | ack policy | bit 8 = Mesh Control present
//   body (CCMP protected) Mesh Control (flags, TTL, 32-bit sequence [, extension addresses]) | LLC/SNAP | payload
package com.openmanet.halow.core.mesh

object MeshData {
    private const val FC_TODS = 0x0100
    private const val FC_FROMDS = 0x0200
    const val QOS_MESH_CONTROL_PRESENT = 0x0100
    const val QOS_ACK_NONE = 0x0020
    const val DEFAULT_TTL = 31 // dot11MeshTTL's default in mac80211
    private val LLC_SNAP = byteArrayOf(0xAA.toByte(), 0xAA.toByte(), 0x03, 0x00, 0x00, 0x00)

    /**
     * A mesh data frame with its protection removed.
     * [ra] and [ta] are the hop addresses; [da] and [sa] the mesh-level destination and source.
     * [extended] is true if the Mesh Control carried extension addresses (proxied traffic), which are not interpreted.
     */
    class Frame(
        val ra: ByteArray,
        val ta: ByteArray,
        val da: ByteArray,
        val sa: ByteArray,
        val tid: Int,
        val ttl: Int,
        val meshSeq: Long,
        val etherType: Int,
        val payload: ByteArray,
        val extended: Boolean,
    ) {
        val group: Boolean get() = (da[0].toInt() and 1) != 0
    }

    /**
     * [header] is the MAC header of a decrypted QoS data frame (as returned by [Ccmp.decrypt]) and [body] its plain
     * body; null if it is not a mesh data frame with an LLC/SNAP payload.
     */
    fun parse(header: ByteArray, body: ByteArray): Frame? {
        val h = Ccmp.macHeaderLen(header)
        if (h < 0 || header.size < h) return null
        val fc = (header[0].toInt() and 0xFF) or ((header[1].toInt() and 0xFF) shl 8)
        if ((fc shr 4) and 8 == 0) return null // QoS data only
        val toDs = fc and FC_TODS != 0
        val fromDs = fc and FC_FROMDS != 0
        val qcOff = if (toDs && fromDs) 30 else 24
        val qc = (header[qcOff].toInt() and 0xFF) or ((header[qcOff + 1].toInt() and 0xFF) shl 8)
        if (qc and QOS_MESH_CONTROL_PRESENT == 0) return null

        val a1 = header.copyOfRange(4, 10)
        val a2 = header.copyOfRange(10, 16)
        val a3 = header.copyOfRange(16, 22)
        val da: ByteArray
        val sa: ByteArray
        when {
            toDs && fromDs -> { da = a3; sa = header.copyOfRange(24, 30) }
            !toDs && fromDs -> { da = a1; sa = a3 }
            else -> return null
        }

        if (body.size < 6) return null
        val flags = body[0].toInt() and 0xFF
        val ttl = body[1].toInt() and 0xFF
        val seq = (body[2].toLong() and 0xFF) or ((body[3].toLong() and 0xFF) shl 8) or
            ((body[4].toLong() and 0xFF) shl 16) or ((body[5].toLong() and 0xFF) shl 24)
        val ext = when (flags and 3) { 0 -> 0; 1 -> 6; 2 -> 12; else -> return null }
        var o = 6 + ext
        if (body.size < o + 8) return null
        for (i in 0 until 6) if (body[o + i] != LLC_SNAP[i]) return null
        val etherType = ((body[o + 6].toInt() and 0xFF) shl 8) or (body[o + 7].toInt() and 0xFF)
        o += 8
        return Frame(a1, a2, da, sa, qc and 0xF, ttl, seq, etherType, body.copyOfRange(o, body.size), ext != 0)
    }

    /** An unprotected MAC header plus plain body, ready for [Ccmp.encrypt]. */
    class Built(val header: ByteArray, val body: ByteArray)

    /**
     * Builds a frame we originate: [ra] is the next hop (the destination itself for a neighbour), [da]/[sa] the
     * mesh-level addresses. Group addressed frames use three addresses and ask for no acknowledgement.
     */
    fun build(
        ra: ByteArray,
        ta: ByteArray,
        da: ByteArray,
        sa: ByteArray,
        tid: Int,
        seq12: Int,
        meshSeq: Long,
        ttl: Int,
        etherType: Int,
        payload: ByteArray,
    ): Built {
        val group = (da[0].toInt() and 1) != 0
        val fc = 0x0088 or if (group) FC_FROMDS else (FC_TODS or FC_FROMDS)
        val qc = (tid and 0xF) or (if (group) QOS_ACK_NONE else 0) or QOS_MESH_CONTROL_PRESENT
        val sc = (seq12 and 0xFFF) shl 4
        val h = java.io.ByteArrayOutputStream(32)
        h.write(fc and 0xFF); h.write(fc shr 8)
        h.write(0); h.write(0) // duration, filled in by the radio
        if (group) {
            h.write(da); h.write(ta); h.write(sa)
        } else {
            h.write(ra); h.write(ta); h.write(da)
        }
        h.write(sc and 0xFF); h.write(sc shr 8)
        if (!group) h.write(sa) // A4
        h.write(qc and 0xFF); h.write(qc shr 8)

        val b = java.io.ByteArrayOutputStream(payload.size + 16)
        b.write(0) // mesh flags: no address extension
        b.write(ttl)
        for (i in 0 until 4) b.write((meshSeq shr (8 * i)).toInt() and 0xFF)
        b.write(LLC_SNAP)
        b.write(etherType shr 8); b.write(etherType and 0xFF)
        b.write(payload)
        return Built(h.toByteArray(), b.toByteArray())
    }
}
