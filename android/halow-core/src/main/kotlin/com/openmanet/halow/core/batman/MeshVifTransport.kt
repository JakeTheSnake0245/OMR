// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.batman

import com.openmanet.halow.core.mesh.MeshVif

/** Carries batman-adv packets as the payload of mesh data frames (EtherType 0x4305) on a [MeshVif]. */
class MeshVifTransport(private val vif: MeshVif) : BatTransport {
    override val mac: ByteArray
        get() = vif.macAddress

    override fun send(da: ByteArray, packet: ByteArray): Boolean = vif.sendData(da, Bat.ETHERTYPE, packet)

    companion object {
        /**
         * The soft interface's own address: the chip's with the locally-administered bit set and the last octet
         * perturbed, so it is stable per device, distinct from the originator address, and never collides with one.
         */
        fun clientMacFor(mesh: ByteArray): ByteArray =
            mesh.copyOf().also {
                it[0] = (it[0].toInt() or 0x02).toByte()
                it[5] = (it[5].toInt() xor 0x5A).toByte()
            }
    }
}
