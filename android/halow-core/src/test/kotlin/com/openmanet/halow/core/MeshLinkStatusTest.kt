// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.mesh.MeshLinkStatus
import com.openmanet.halow.core.mesh.MeshLinkStatus.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MeshLinkStatusTest {
    private fun k(
        running: Boolean = true, failed: Boolean = false, joined: Boolean = true, links: Int = 0, nodes: Int = 0,
        addr: Boolean = false, own: Boolean = false, alone: Long = 0,
    ) = MeshLinkStatus.classify(running, failed, joined, links, nodes, addr, own, alone)

    @Test
    fun `off, failed and starting come first, whatever else is true`() {
        assertEquals(Kind.OFF, k(running = false))
        assertEquals(Kind.OFF, k(running = false, nodes = 3, addr = true), "stale counts do not matter once it is off")
        assertEquals(Kind.FAILED, k(failed = true, running = false))
        assertEquals(Kind.FAILED, k(failed = true, nodes = 2, addr = true))
        assertEquals(Kind.STARTING, k(joined = false))
        assertEquals(Kind.STARTING, k(joined = false, nodes = 2), "not on the air yet: starting, not connected")
    }

    @Test
    fun `on the air with nobody is looking at first and cannot find anyone after twenty seconds`() {
        assertEquals(Kind.LOOKING, k(alone = 0))
        assertEquals(Kind.LOOKING, k(alone = MeshLinkStatus.LOOKING_MS - 1))
        assertEquals(Kind.NO_PEERS, k(alone = MeshLinkStatus.LOOKING_MS))
        assertEquals(Kind.NO_PEERS, k(alone = 3_600_000), "an hour alone is still: cannot find anyone")
    }

    @Test
    fun `a radio link without a reachable node yet is linking, even if it has been quiet a while`() {
        assertEquals(Kind.LINKING, k(links = 1))
        assertEquals(Kind.LINKING, k(links = 2, alone = 999_999), "a node in range is not 'cannot find anyone'")
    }

    @Test
    fun `connected is told apart by address`() {
        assertEquals(Kind.GETTING_ADDRESS, k(nodes = 2))
        assertEquals(Kind.GETTING_ADDRESS, k(nodes = 1, links = 1))
        assertEquals(Kind.CONNECTED, k(nodes = 2, addr = true))
        assertEquals(Kind.CONNECTED_OWN_ADDRESS, k(nodes = 1, addr = true, own = true))
    }

    @Test
    fun `reachable nodes win over a missing radio link count (a node can be reached through another)`() {
        assertEquals(Kind.CONNECTED, k(links = 0, nodes = 3, addr = true))
    }

    @Test
    fun `an own address with nobody about is not connected`() {
        // two phones alone before they have met: the phone has taken its own address but nobody is there
        assertEquals(Kind.LOOKING, k(addr = true, own = true))
        assertEquals(Kind.NO_PEERS, k(addr = true, own = true, alone = 60_000))
    }

    @Test
    fun `which kinds count as good and which need attention`() {
        assertTrue(MeshLinkStatus.isConnected(Kind.CONNECTED))
        assertTrue(MeshLinkStatus.isConnected(Kind.CONNECTED_OWN_ADDRESS))
        listOf(Kind.OFF, Kind.FAILED, Kind.STARTING, Kind.LOOKING, Kind.NO_PEERS, Kind.LINKING, Kind.GETTING_ADDRESS)
            .forEach { assertFalse(MeshLinkStatus.isConnected(it), "$it") }
        assertTrue(MeshLinkStatus.needsAttention(Kind.NO_PEERS))
        assertTrue(MeshLinkStatus.needsAttention(Kind.FAILED))
        listOf(Kind.OFF, Kind.STARTING, Kind.LOOKING, Kind.LINKING, Kind.GETTING_ADDRESS, Kind.CONNECTED, Kind.CONNECTED_OWN_ADDRESS)
            .forEach { assertFalse(MeshLinkStatus.needsAttention(it), "$it") }
    }
}
