// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.capture

/**
 * A light-weight reader for received 802.11ah (S1G) frames — enough to say what was heard (beacons,
 * probes, data, mesh action frames) without a full dissector. The chip delivers frames in their on-air S1G
 * format (the Linux driver's dot11ah layer converts them for mac80211, which we do not have).
 */
object S1gFrames {
    data class Summary(
        val kind: String,
        val source: String? = null,
        val destination: String? = null,
        val bssid: String? = null,
        val ssid: String? = null,
        val meshId: String? = null,
        val note: String = "",
    ) {
        override fun toString(): String =
            buildString {
                append(kind)
                source?.let { append(" sa=$it") }
                destination?.let { append(" da=$it") }
                bssid?.let { append(" bssid=$it") }
                ssid?.let { append(" ssid='$it'") }
                meshId?.let { append(" meshid='$it'") }
                if (note.isNotEmpty()) append(" ($note)")
            }
    }

    private val MGMT = arrayOf(
        "assoc-req", "assoc-resp", "reassoc-req", "reassoc-resp", "probe-req", "probe-resp", "timing-adv", "reserved",
        "beacon", "atim", "disassoc", "auth", "deauth", "action", "action-noack", "reserved",
    )

    fun mac(b: ByteArray, o: Int): String = (0 until 6).joinToString(":") { "%02x".format(b[o + it]) }

    fun summarize(f: ByteArray): Summary {
        if (f.size < 2) return Summary("runt")
        val fc = (f[0].toInt() and 0xFF) or ((f[1].toInt() and 0xFF) shl 8)
        val pv = fc and 3
        val type = (fc shr 2) and 3
        val subtype = (fc shr 4) and 0xF

        if (pv == 1) return Summary("PV1", note = "S1G protocol-version-1 frame, ${f.size} B")
        if (pv != 0) return Summary("pv$pv", note = "${f.size} B")

        return when (type) {
            0 -> mgmt(f, subtype)
            1 -> Summary("ctl/${controlName(subtype)}", note = "${f.size} B")
            2 -> data(f, fc, subtype)
            else -> extension(f, fc, subtype)
        }
    }

    private fun mgmt(f: ByteArray, subtype: Int): Summary {
        val name = MGMT[subtype]
        if (f.size < 24) return Summary("mgmt/$name", note = "short ${f.size} B")
        val da = mac(f, 4); val sa = mac(f, 10); val bssid = mac(f, 16)
        var ssid: String? = null
        var meshId: String? = null
        val ieStart = when (subtype) { 8, 5 -> 36; 4 -> 24; else -> -1 } // beacon/probe-resp fixed fields: ts(8)+bi(2)+cap(2)
        if (ieStart in 0..f.size) {
            for ((id, data) in ies(f, ieStart)) {
                when (id) {
                    0 -> ssid = String(data, Charsets.ISO_8859_1)
                    114 -> meshId = String(data, Charsets.ISO_8859_1)
                }
            }
        }
        return Summary("mgmt/$name", sa, da, bssid, ssid, meshId)
    }

    private fun data(f: ByteArray, fc: Int, subtype: Int): Summary {
        val toDs = fc shr 8 and 1; val fromDs = fc shr 9 and 1
        val qos = subtype and 8 != 0
        if (f.size < 24) return Summary("data", note = "short ${f.size} B")
        val a1 = mac(f, 4); val a2 = mac(f, 10); val a3 = mac(f, 16)
        return Summary(if (qos) "data/qos" else "data", source = a2, destination = a1, bssid = a3,
            note = "toDS=$toDs fromDS=$fromDs ${f.size} B" + if (fc shr 14 and 1 == 1) " protected" else "")
    }

    /** Frame type 3 = extension; subtype 1 = S1G beacon (IEEE 802.11-2020 9.3.4.2). */
    private fun extension(f: ByteArray, fc: Int, subtype: Int): Summary {
        if (subtype != 1) return Summary("ext/$subtype", note = "${f.size} B")
        // S1G beacon: FC(2) duration(2) SA(6) timestamp(4) change-seq(1) [next TBTT(3)] [compressed SSID(4)] [ANO(1)] IEs
        if (f.size < 15) return Summary("s1g-beacon", note = "short ${f.size} B")
        val nextTbtt = fc shr 8 and 1 == 1
        val compSsid = fc shr 9 and 1 == 1
        val ano = fc shr 10 and 1 == 1
        val sa = mac(f, 4)
        var o = 15 // after FC(2) duration(2) SA(6) timestamp(4) change-sequence(1)
        var ssidCrc: Int? = null
        if (nextTbtt) o += 3
        if (compSsid && f.size >= o + 4) { ssidCrc = (0 until 4).fold(0) { a, i -> a or ((f[o + i].toInt() and 0xFF) shl (8 * i)) }; o += 4 }
        if (ano) o += 1
        var ssid: String? = null
        var meshId: String? = null
        if (o <= f.size) for ((id, data) in ies(f, o)) {
            when (id) { 0 -> ssid = String(data, Charsets.ISO_8859_1); 114 -> meshId = String(data, Charsets.ISO_8859_1) }
        }
        return Summary("s1g-beacon", source = sa, ssid = ssid, meshId = meshId,
            note = "${f.size} B" + (ssidCrc?.let { " ssid-crc32=0x%08x".format(it) } ?: ""))
    }

    private fun controlName(subtype: Int) = when (subtype) {
        4 -> "beamforming"; 5 -> "vht-ndp-ann"; 6 -> "ctl-ext"; 7 -> "wrapper"; 8 -> "bar"; 9 -> "back"
        10 -> "ps-poll"; 11 -> "rts"; 12 -> "cts"; 13 -> "ack"; 14 -> "cf-end"; 15 -> "cf-end-ack"; else -> "st$subtype"
    }

    /** Parse (id, data) information elements from [start]; stops quietly at a truncated element. */
    fun ies(f: ByteArray, start: Int): List<Pair<Int, ByteArray>> {
        val out = ArrayList<Pair<Int, ByteArray>>()
        var o = start
        while (o + 2 <= f.size) {
            val id = f[o].toInt() and 0xFF
            val len = f[o + 1].toInt() and 0xFF
            if (o + 2 + len > f.size) break
            out += id to f.copyOfRange(o + 2, o + 2 + len)
            o += 2 + len
        }
        return out
    }
}
