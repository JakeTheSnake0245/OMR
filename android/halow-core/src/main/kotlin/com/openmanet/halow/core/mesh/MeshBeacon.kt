// SPDX-License-Identifier: GPL-2.0-or-later
//
// S1G mesh beacon builder. Port of the Linux Morse stack's beacon path for a mesh point:
//   morse_beacon_generate / morse_beacon_convert_ies_and_populate_skb (beacon.c:343, :167),
//   morse_dot11ah_beacon_to_s1g (dot11ah/tx_11n_to_s1g.c:864), and the mesh elements mac80211 adds
//   (Mesh ID, Mesh Configuration, IEEE 802.11-2020 §9.4.2.99 / §9.4.2.97).
// The element encodings live in s1g/; this file only decides which elements go in and in which order. A golden test
// reproduces a real HT-HD01 beacon byte for byte (minus the FCS the chip appends).
package com.openmanet.halow.core.mesh

import com.openmanet.halow.core.s1g.S1gBeaconCompat
import com.openmanet.halow.core.s1g.S1gOperatingChannel
import com.openmanet.halow.core.s1g.S1gOperation
import com.openmanet.halow.core.s1g.S1gShortBeaconInterval
import java.io.ByteArrayOutputStream

/** The element ids used in S1G beacons (IEEE 802.11-2020 Table 9-92). */
object Eid {
    const val SSID = 0
    const val SUPPORTED_RATES = 1
    const val TIM = 5
    const val RSN = 48
    const val MESH_CONFIG = 113
    const val MESH_ID = 114
    const val BEACON_TIMING = 120
    const val S1G_BEACON_COMPAT = 213
    const val S1G_SHORT_BEACON_INTERVAL = 214
    const val S1G_CAPABILITIES = 217
    const val S1G_OPERATION = 232
}

/** Mesh Configuration element (802.11 §9.4.2.97), 7 bytes. */
data class MeshConfigIe(
    val pathSelectionProtocol: Int = 1, // HWMP
    val pathSelectionMetric: Int = 1, // airtime
    val congestionControl: Int = 0,
    val synchronization: Int = 1, // neighbour offset
    val authenticationProtocol: Int = 1, // SAE
    val connectedToMeshGate: Boolean = false,
    val numPeerings: Int = 0,
    val connectedToAs: Boolean = false,
    val acceptingPeerings: Boolean = true,
    val forwarding: Boolean = false,
    val mbcaEnabled: Boolean = false,
) {
    fun toBytes(): ByteArray {
        val formation =
            (if (connectedToMeshGate) 1 else 0) or ((numPeerings and 0x3F) shl 1) or (if (connectedToAs) 0x80 else 0)
        val caps =
            (if (acceptingPeerings) 0x01 else 0) or (if (forwarding) 0x08 else 0) or (if (mbcaEnabled) 0x10 else 0)
        return byteArrayOf(
            pathSelectionProtocol.toByte(), pathSelectionMetric.toByte(), congestionControl.toByte(),
            synchronization.toByte(), authenticationProtocol.toByte(), formation.toByte(), caps.toByte(),
        )
    }
}

class MeshBeaconParams(
    val sa: ByteArray,
    val meshId: ByteArray,
    val beaconIntervalTu: Int,
    val dtimPeriod: Int,
    val channel: S1gOperatingChannel,
    /** RSN element exactly as wpa_supplicant supplied it (id + length + body), or null for an open mesh. */
    val rsnElement: ByteArray?,
    val meshConfig: MeshConfigIe,
    /** S1G Capabilities body derived from the chip (s1g.S1gCapabilities.build). */
    val s1gCapabilities: ByteArray,
    /** The 802.11 capability field the Linux stack puts into the compatibility element: privacy (bit 4) with RSN. */
    val capabilityInfo: Int = if (rsnElement != null) 0x0050 else 0x0040,
) {
    init {
        require(sa.size == 6)
        require(meshId.size in 0..32)
        require(s1gCapabilities.size == 15) { "S1G capabilities must be 15 bytes" }
    }
}

object MeshBeacon {
    private const val FC_S1G_BEACON = 0x001C // extension frame (type 3), subtype 1
    private const val FC_SECURITY_SUPPORTED = 0x4000

    /** Fixed part of an S1G beacon before the elements: FC, duration, SA, timestamp, change sequence. */
    const val HEADER_SIZE = 2 + 2 + 6 + 4 + 1

    /**
     * Builds a *long* S1G beacon (dtim period 1 always yields long beacons, mesh never uses the compressed SSID).
     * [timestampUs] is the low 32 bits of time since the interface started
     * (morse_mac_generate_timestamp_for_frame); the chip does not keep a TSF.
     */
    fun build(
        p: MeshBeaconParams,
        timestampUs: Long,
        changeSeq: Int = 0,
        dtimCount: Int = 0,
        /**
         * MBCA: reserve a Beacon Timing element with room for this many neighbours. Linux inserts the element zeroed
         * (morse_insert_beacon_timing_element, beacon.c:104) and the firmware fills in the neighbours' TBTT data on air.
         */
        beaconTimingNeighbors: Int = 0,
    ): ByteArray {
        val out = ByteArrayOutputStream(160)
        var fc = FC_S1G_BEACON or p.channel.fcBssBwBits
        if (p.rsnElement != null) fc = fc or FC_SECURITY_SUPPORTED
        out.le16(fc)
        out.le16(0) // duration
        out.write(p.sa)
        out.le32(timestampUs)
        out.write(changeSeq and 0xFF)

        // Element order is the one the Linux stack emits (morse_dot11_insert_ordered_ies_from_ies_mask).
        out.element(
            Eid.S1G_BEACON_COMPAT,
            S1gBeaconCompat.body(p.capabilityInfo, p.beaconIntervalTu, p.dtimPeriod, (timestampUs ushr 32).toInt()),
        )
        // The S1G TIM element in a beacon with nothing buffered is just the DTIM count and period.
        out.element(Eid.TIM, byteArrayOf(dtimCount.toByte(), p.dtimPeriod.toByte()))
        out.element(Eid.S1G_CAPABILITIES, p.s1gCapabilities)
        out.element(Eid.S1G_OPERATION, S1gOperation.of(p.channel).toBytes())
        out.element(Eid.S1G_SHORT_BEACON_INTERVAL, S1gShortBeaconInterval.body(p.beaconIntervalTu))
        out.element(Eid.SSID, ByteArray(0)) // wildcard SSID: a mesh is identified by its Mesh ID
        p.rsnElement?.let { out.write(it) }
        out.element(Eid.MESH_ID, p.meshId)
        out.element(Eid.MESH_CONFIG, p.meshConfig.toBytes())
        if (beaconTimingNeighbors > 0) {
            // report-control octet, then 6 octets per neighbour: station id, TBTT (3), beacon interval (2)
            out.element(Eid.BEACON_TIMING, ByteArray(1 + BEACON_TIMING_ENTRY * beaconTimingNeighbors))
        }
        return out.toByteArray()
    }

    /** sizeof(struct mesh_neighbor_beacon_info) (mesh.h:85) */
    const val BEACON_TIMING_ENTRY = 6

    private fun ByteArrayOutputStream.le16(v: Int) { write(v and 0xFF); write((v shr 8) and 0xFF) }
    private fun ByteArrayOutputStream.le32(v: Long) { for (i in 0..3) write(((v ushr (8 * i)) and 0xFF).toInt()) }
    private fun ByteArrayOutputStream.element(id: Int, body: ByteArray) { write(id); write(body.size); write(body) }
}
