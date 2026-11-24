// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.net

/**
 * A DHCP lease as the host stack got it, and as it is kept between runs.
 *
 * Why it is kept: the OpenMANET radios keep their address across a power cycle, a battery change or a restart, and
 * whatever is attached to them carries on with the same address. The phone's dongle did not: every start asked for an
 * address from scratch, waited for somebody to answer, and often got a different one (the same phone was .135, .151,
 * .146, .162 in one night), so ATAK, the VPN and every peer's idea of where the phone is changed each time. With the
 * last lease on disk the phone starts with its old address at once, then asks the server to confirm it (RFC 2131
 * INIT-REBOOT): an ACK keeps it, a NAK means this is another network and a fresh discovery follows, and silence keeps
 * the address until the lease runs out.
 *
 * [network] says which mesh it belongs to (the profile) so another network never inherits it. [viaGateway] says the
 * request went to the mesh's gateway (see LeaseRefresh), so a lease taken from some other node is not mistaken for
 * the gateway's.
 */
data class Lease(
    val ip: Int,
    val prefix: Int,
    val router: Int,
    val dns: Int,
    val server: Int,
    val seconds: Long,
    val acquiredAtMs: Long,
    val network: String = "",
    val viaGateway: Boolean = false,
) {
    /** Milliseconds of the lease left at [nowMs]; zero or less once it has run out. */
    fun remainingMs(nowMs: Long): Long = acquiredAtMs + seconds * 1000 - nowMs

    fun encode(): String =
        buildString {
            appendLine(HEADER)
            appendLine("network=${network.replace('\n', ' ')}")
            appendLine("ip=${Inet.ipString(ip)}")
            appendLine("prefix=$prefix")
            appendLine("router=${Inet.ipString(router)}")
            appendLine("dns=${Inet.ipString(dns)}")
            appendLine("server=${Inet.ipString(server)}")
            appendLine("seconds=$seconds")
            appendLine("acquired=$acquiredAtMs")
            appendLine("gateway=$viaGateway")
        }

    companion object {
        private const val HEADER = "openroute-lease-1"

        private const val MAX_SECONDS = 10L * 365 * 24 * 3600

        /** Reads what [encode] wrote; null for anything that is not a sane lease. Never throws. */
        fun decode(text: String): Lease? =
            try {
                val lines = text.lines()
                if (lines.firstOrNull()?.trim() != HEADER) {
                    null
                } else {
                    val f = lines.drop(1).mapNotNull { l ->
                        val i = l.indexOf('=')
                        if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
                    }.toMap()
                    val ip = Inet.ip(f.getValue("ip"))
                    val prefix = f.getValue("prefix").toInt()
                    val seconds = f.getValue("seconds").toLong()
                    if (ip == 0 || prefix !in 8..30 || seconds <= 0 || seconds > MAX_SECONDS) {
                        null
                    } else {
                        Lease(
                            ip = ip,
                            prefix = prefix,
                            router = Inet.ip(f.getValue("router")),
                            dns = Inet.ip(f.getValue("dns")),
                            server = Inet.ip(f.getValue("server")),
                            seconds = seconds,
                            acquiredAtMs = f.getValue("acquired").toLong(),
                            network = f["network"].orEmpty(),
                            viaGateway = f["gateway"] == "true",
                        )
                    }
                }
            } catch (_: Exception) {
                null
            }
    }
}
