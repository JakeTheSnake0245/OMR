// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.net

/**
 * What an alfred client needs from the network: listen on a UDP port, and send a datagram to an IPv6 link-local address.
 * The LongWave dongle's own IPv6 stack ([Ipv6Host]) provides it, and so does an ordinary Android socket on a Wi-Fi or
 * Ethernet link to an OpenMANET node, so the same client reads the mesh's records on either.
 */
interface UdpTransport {
    /** Calls [handler] for each datagram that arrives on [port]. Replaces an earlier handler for that port. */
    fun listen(port: Int, handler: Ipv6Host.UdpHandler)

    /** Sends [payload] to [dst] (16 bytes) from [srcPort]; false when it could not be sent. */
    fun sendUdp(dst: ByteArray, dstPort: Int, srcPort: Int, payload: ByteArray): Boolean
}
