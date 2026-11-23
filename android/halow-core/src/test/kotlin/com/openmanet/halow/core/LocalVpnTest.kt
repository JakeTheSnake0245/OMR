// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.mesh.LocalVpn
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalVpnTest {

    private fun LocalVpn.ask(
        now: Long,
        enabled: Boolean = true,
        meshUp: Boolean = true,
        vpnPresent: Boolean = false,
        permitted: Boolean = true,
    ) = shouldStart(now, enabled, meshUp, vpnPresent, permitted)

    @Test
    fun `mesh up and no VPN interface means start one`() {
        assertTrue(LocalVpn().ask(0))
    }

    @Test
    fun `nothing starts while the mesh is not up`() {
        assertFalse(LocalVpn().ask(0, meshUp = false))
    }

    @Test
    fun `an existing VPN interface is left alone, the tailnet's included`() {
        assertFalse(LocalVpn().ask(0, vpnPresent = true))
    }

    @Test
    fun `switched off in the settings means never`() {
        assertFalse(LocalVpn().ask(0, enabled = false))
    }

    @Test
    fun `without Android's VPN permission it does not try`() {
        // starting would only raise a consent dialog out of nowhere
        assertFalse(LocalVpn().ask(0, permitted = false))
    }

    @Test
    fun `a start that did not stick is retried only after the gap`() {
        val v = LocalVpn(retryGapMs = 15_000)
        assertTrue(v.ask(0))
        assertFalse(v.ask(3_000))
        assertFalse(v.ask(14_999))
        assertTrue(v.ask(15_000))
    }

    @Test
    fun `once the interface exists the next loss is acted on at once`() {
        val v = LocalVpn(retryGapMs = 15_000)
        assertTrue(v.ask(0))
        assertFalse(v.ask(2_000, vpnPresent = true)) // it came up
        // the person disconnects the tailnet: the interface goes away, the mesh is still up
        assertTrue(v.ask(5_000))
    }
}
