// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

/**
 * What the mesh is doing, in the terms a person in the field cares about, not the radio's own vocabulary ("beaconing" says
 * nothing to an operator). It answers: is it off, starting, looking for other nodes, unable to find any, connected, and if
 * connected, to how many and with what address. One function, so every screen says the same thing.
 */
object MeshLinkStatus {
    enum class Kind {
        /** The mesh is switched off or not started. */
        OFF,

        /** It tried to start and could not. */
        FAILED,

        /** The radio is starting and joining the network. */
        STARTING,

        /** On the air and listening, and it has not been long enough to say nobody is there. */
        LOOKING,

        /** On the air for a while now and nobody answers: no other node in range, or one with another name or key. */
        NO_PEERS,

        /** A node is in radio range but the mesh has not yet shown any node as reachable. */
        LINKING,

        /** Connected to other nodes, still without an address of its own on the mesh. */
        GETTING_ADDRESS,

        /** Connected, with an address from the mesh's DHCP (or a kept one). */
        CONNECTED,

        /** Connected, with an address the phone chose itself because no DHCP server answered. */
        CONNECTED_OWN_ADDRESS,
    }

    /** How long a phone that is on the air and hears nobody keeps saying "looking" before it says it cannot find anyone. */
    const val LOOKING_MS = 20_000L

    /**
     * @param running the mesh has been started (not stopped, not failed)
     * @param failed it tried to start and failed
     * @param joined the radio has joined the network (it is on the air)
     * @param radioLinks nodes the radio is linked to directly
     * @param nodes nodes the mesh software can reach (directly or through others)
     * @param hasAddress the phone has an IPv4 address on the mesh
     * @param ownAddress that address is one it chose itself
     * @param aloneMs how long it has had no radio link and no reachable node (0 if it has one now)
     */
    fun classify(
        running: Boolean,
        failed: Boolean,
        joined: Boolean,
        radioLinks: Int,
        nodes: Int,
        hasAddress: Boolean,
        ownAddress: Boolean,
        aloneMs: Long,
    ): Kind = when {
        failed -> Kind.FAILED
        !running -> Kind.OFF
        !joined -> Kind.STARTING
        nodes > 0 && !hasAddress -> Kind.GETTING_ADDRESS
        nodes > 0 && ownAddress -> Kind.CONNECTED_OWN_ADDRESS
        nodes > 0 -> Kind.CONNECTED
        radioLinks > 0 -> Kind.LINKING
        aloneMs >= LOOKING_MS -> Kind.NO_PEERS
        else -> Kind.LOOKING
    }

    /** True when the status is a good one to show in green: other nodes are reachable and the phone has an address. */
    fun isConnected(k: Kind) = k == Kind.CONNECTED || k == Kind.CONNECTED_OWN_ADDRESS

    /** True when a person should look at something: nobody found, or a start that failed. */
    fun needsAttention(k: Kind) = k == Kind.NO_PEERS || k == Kind.FAILED
}
