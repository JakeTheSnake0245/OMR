// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.net

/**
 * When to ask for an address again because the mesh's gateway turned up after the lease was taken.
 *
 * Why this exists: a phone sends its DHCP request to the gateway the batman-adv way (BatmanNode), but only when it
 * knows a gateway. Switch everything on together and the base, which takes a couple of minutes to boot, is not there
 * yet: after a short wait the request is broadcast, and the nearest DHCP server answers, which can be a node with no
 * uplink (the HD01 on the Mac, `via 10.41.254.113`). The lease lasts twelve hours, so the phone would sit behind a
 * dead gateway until its mesh restarted. Seen on both phones on 2026-11-24 after the base came back.
 *
 * So: if the lease did not come through a gateway and one announces itself later, ask once more, now through the
 * gateway. The old address stays in use until the new lease arrives ([HostStack.rediscover]), and if the answer is the
 * same address and router nothing changes at all. A lease kept from an earlier run (see [Lease.viaGateway]) starts out
 * with what it was.
 */
class LeaseRefresh(restoredViaGateway: Boolean? = null) {
    private var viaGatewayAtBind: Boolean? = restoredViaGateway
    private var done = false

    /**
     * Call on every tick of the mesh loop. Returns true exactly once, when the lease should be asked for again.
     * [bound] is whether the host has a DHCP lease, [gatewayKnown] whether a gateway server has announced itself, and
     * [viaGateway] whether a DHCP request of this run went to the gateway.
     */
    fun shouldRediscover(bound: Boolean, gatewayKnown: Boolean, viaGateway: Boolean): Boolean {
        if (!bound) return false
        if (viaGateway) viaGatewayAtBind = true // the lease was confirmed through the gateway: nothing to correct
        val atBind = viaGatewayAtBind
        if (atBind == null) {
            viaGatewayAtBind = viaGateway // the first time we are bound: did the request go to a gateway?
            return false
        }
        if (!atBind && gatewayKnown && !done) {
            done = true
            return true
        }
        return false
    }
}
