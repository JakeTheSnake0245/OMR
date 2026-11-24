// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.net.LeaseRefresh
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LeaseRefreshTest {
    @Test
    fun `a lease that came through the gateway is never asked for again`() {
        val r = LeaseRefresh()
        assertFalse(r.shouldRediscover(bound = false, gatewayKnown = true, viaGateway = false))
        assertFalse(r.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = true))
        repeat(5) { assertFalse(r.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = true)) }
    }

    @Test
    fun `a lease taken before any gateway is asked for again, once, when one announces itself`() {
        val r = LeaseRefresh()
        assertFalse(r.shouldRediscover(bound = false, gatewayKnown = false, viaGateway = false)) // still discovering
        assertFalse(r.shouldRediscover(bound = true, gatewayKnown = false, viaGateway = false)) // bound, no gateway: remembered
        assertFalse(r.shouldRediscover(bound = true, gatewayKnown = false, viaGateway = false))
        assertTrue(r.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = false)) // the base finished booting
        assertFalse(r.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = false)) // once only
        assertFalse(r.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = false))
    }

    @Test
    fun `nothing happens while the host is not bound, even with a gateway`() {
        val r = LeaseRefresh()
        assertFalse(r.shouldRediscover(bound = true, gatewayKnown = false, viaGateway = false))
        assertFalse(r.shouldRediscover(bound = false, gatewayKnown = true, viaGateway = false)) // renewing: not now
        assertTrue(r.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = false))
    }

    @Test
    fun `a lease kept from an earlier run starts out as it was`() {
        val fromGateway = LeaseRefresh(restoredViaGateway = true)
        assertFalse(fromGateway.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = false))

        val fromElsewhere = LeaseRefresh(restoredViaGateway = false)
        assertFalse(fromElsewhere.shouldRediscover(bound = false, gatewayKnown = true, viaGateway = false)) // confirming
        assertTrue(fromElsewhere.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = false))
    }

    @Test
    fun `a kept lease that the gateway then confirms is not asked for again`() {
        val r = LeaseRefresh(restoredViaGateway = false)
        // the confirmation request went to the gateway (as soon as it was known) and was acknowledged
        assertFalse(r.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = true))
        assertFalse(r.shouldRediscover(bound = true, gatewayKnown = true, viaGateway = true))
    }
}
