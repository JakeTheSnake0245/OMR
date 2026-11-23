// SPDX-License-Identifier: GPL-2.0-or-later
//
// Mesh Peering Management (MPM) action frames between the 11n-style form wpa_supplicant builds and parses, and the S1G
// form on the air. Port of morse_driver tag mm8108-2.2.3:
//   TX  morse_dot11ah_mpm_frame_to_s1g           dot11ah/tx_11n_to_s1g.c:1094
//       morse_dot11ah_mask_ies                    dot11ah/ie.c (what is dropped)
//       morse_mgmt_mesh_peering_mgmt_ies_order    dot11ah/ie.c:256 (what is kept, and in which order)
//   RX  morse_dot11ah_s1g_to_mpm_frame            dot11ah/rx_s1g_to_11n.c:1580
//       morse_dot11ah_insert_required_rx_ie       dot11ah/rx_s1g_to_11n.c:600 (synthetic Supported Rates first)
//       morse_dot11_mpm_frame_ies / _is_mpm_frame mesh.h:137 / :148
//
// Why it matters beyond looking right: in Morse's hostap fork AMPE authenticates only the first six bytes of the action
// body (category, action, capability, and the id and length of the *first element*) — MESH_RSN_FRAME_MIC_OFFSET in
// wpa_supplicant/mesh_rsn.c — so both ends must present the same first element to the supplicant. That element is the
// synthetic Supported Rates, 01 08 …, regardless of what the sender really had.
//
// Not ported: the HT/VHT capability and operation elements Linux synthesises from the S1G ones on receive. They are
// optional for peering (wpa_supplicant tolerates their absence) and nothing in the integrity check depends on them.
package com.openmanet.halow.core.mesh

import java.io.ByteArrayOutputStream

object MpmFrames {
    private const val HEADER = 24
    private const val CATEGORY_SELF_PROTECTED = 15
    const val PEERING_OPEN = 1
    const val PEERING_CONFIRM = 2
    const val PEERING_CLOSE = 3

    /** __s1g_supp_rates_ie (rx_s1g_to_11n.c:119): the element wpa_supplicant is shown instead of the sender's. */
    val SYNTHETIC_RATES: ByteArray = byteArrayOf(
        Eid.SUPPORTED_RATES.toByte(), 8,
        0x02, 0x04, 0x0b, 0x8c.toByte(), 0x16, 0x98.toByte(), 0x24, 0xb0.toByte(),
    )

    // element ids used by the peering frame element order (IEEE 802.11-2020 Table 9-92)
    private const val EID_VENDOR = 221
    private const val EID_EXTENSION = 255
    private const val EID_PEER_MGMT = 117
    private const val EID_CHAN_SWITCH_PARAM = 118
    private const val EID_MESH_AWAKE_WINDOW = 119
    private const val EID_AMPE = 139
    private const val EID_MIC = 140

    /** morse_mgmt_mesh_peering_mgmt_ies_order (ie.c:256). */
    private val S1G_ORDER = intArrayOf(
        EID_VENDOR, Eid.S1G_CAPABILITIES, Eid.S1G_OPERATION, EID_EXTENSION, Eid.RSN, Eid.MESH_ID, Eid.MESH_CONFIG,
        EID_MESH_AWAKE_WINDOW, EID_CHAN_SWITCH_PARAM, EID_PEER_MGMT, EID_MIC,
    )

    /** An unprotected self-protected action frame carrying Peering Open or Confirm (morse_dot11_is_mpm_frame). */
    fun isConvertible(f: ByteArray): Boolean {
        if (f.size < HEADER + 4) return false
        val fc = (f[0].toInt() and 0xFF) or ((f[1].toInt() and 0xFF) shl 8)
        if ((fc shr 2) and 3 != 0 || (fc shr 4) and 0xF != 13) return false // not an action frame
        if (fc and 0x4000 != 0) return false // protected
        val action = f[HEADER + 1].toInt() and 0xFF
        return (f[HEADER].toInt() and 0xFF) == CATEGORY_SELF_PROTECTED && (action == PEERING_OPEN || action == PEERING_CONFIRM)
    }

    /** End of the fixed fields: header, category, action, capability, and the AID in a Confirm. */
    private fun fixedEnd(f: ByteArray) = HEADER + 2 + 2 + if ((f[HEADER + 1].toInt() and 0xFF) == PEERING_CONFIRM) 2 else 0

    private class Element(val id: Int, val raw: ByteArray) // raw = id, length, body

    /** Elements up to and including the MIC element, and the verbatim tail (the encrypted AMPE) after it. */
    private class Parsed(val elements: List<Element>, val tail: ByteArray)

    private fun parse(f: ByteArray, from: Int): Parsed? {
        val els = ArrayList<Element>()
        var o = from
        while (o + 2 <= f.size) {
            val id = f[o].toInt() and 0xFF
            val len = f[o + 1].toInt() and 0xFF
            if (o + 2 + len > f.size) return null
            els += Element(id, f.copyOfRange(o, o + 2 + len))
            o += 2 + len
            if (id == EID_MIC) return Parsed(els, f.copyOfRange(o, f.size)) // everything after the MIC is AMPE ciphertext
        }
        return if (o == f.size) Parsed(els, ByteArray(0)) else null
    }

    /**
     * 11n form from wpa_supplicant -> S1G form for the air. Returns null for a frame that is not an MPM Open/Confirm
     * or that does not parse (the caller sends it unchanged then; peers will reject it, as they would any garbage).
     */
    fun toS1g(frame: ByteArray, s1gCapabilities: ByteArray, s1gOperation: ByteArray): ByteArray? {
        if (!isConvertible(frame)) return null
        val end = fixedEnd(frame)
        if (frame.size < end) return null
        val parsed = parse(frame, end) ?: return null
        val out = ByteArrayOutputStream(frame.size + 32)
        out.write(frame, 0, end)
        for (id in S1G_ORDER) {
            when (id) {
                Eid.S1G_CAPABILITIES -> { out.write(id); out.write(s1gCapabilities.size); out.write(s1gCapabilities) }
                Eid.S1G_OPERATION -> { out.write(id); out.write(s1gOperation.size); out.write(s1gOperation) }
                else -> for (e in parsed.elements) if (e.id == id) out.write(e.raw)
            }
        }
        out.write(parsed.tail)
        return out.toByteArray()
    }

    /** S1G form from the air -> 11n form for wpa_supplicant, or null if it is not a convertible MPM frame. */
    fun toDot11(frame: ByteArray): ByteArray? {
        if (!isConvertible(frame)) return null
        val end = fixedEnd(frame)
        if (frame.size < end) return null
        val parsed = parse(frame, end) ?: return null
        val out = ByteArrayOutputStream(frame.size + 32)
        out.write(frame, 0, end)
        out.write(SYNTHETIC_RATES)
        // insert_required_rx_ie: every received element in ascending id order, except rates, S1G capabilities, the
        // driver-internal vendor element, and the MIC (which goes last, with the AMPE ciphertext behind it)
        val kept = parsed.elements.filter { it.id != Eid.SUPPORTED_RATES && it.id != Eid.S1G_CAPABILITIES && it.id != EID_VENDOR && it.id != EID_MIC }
        for (id in 0..254) for (e in kept) if (e.id == id) out.write(e.raw)
        parsed.elements.firstOrNull { it.id == EID_MIC }?.let { out.write(it.raw) }
        out.write(parsed.tail)
        return out.toByteArray()
    }

    /** The six bytes of the action body that AMPE authenticates (MESH_RSN_FRAME_MIC_OFFSET), for tests and diagnostics. */
    fun aadPrefix(frame: ByteArray): ByteArray = frame.copyOfRange(HEADER, minOf(frame.size, HEADER + 6))
}
