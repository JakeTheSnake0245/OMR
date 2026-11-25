// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.net

import com.openmanet.halow.core.openmanet.NodeAddressing
import com.openmanet.halow.core.openmanet.PeerNode
import java.io.ByteArrayOutputStream

/**
 * A small IPv4 host on the mesh's soft interface (the Ethernet side of the batman-adv node): ARP, a DHCP client
 * (RFC 2131) with a static fallback, ICMP echo both ways, and UDP including multicast groups such as TAK's situational
 * awareness address. It exists so the mesh can be exercised end to end without a VPN, and as the model for what the
 * phone-side bridge must provide. No TCP, no IP fragmentation; frames that need either are counted and dropped.
 *
 * Frames in and out are Ethernet frames, exactly what bat0 would carry. All public methods are synchronized; callbacks
 * run inside that lock, so keep them short.
 */
class HostStack(
    val mac: ByteArray,
    private val transmit: (ByteArray) -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val random: java.util.Random = java.util.Random(),
    private val log: (String) -> Unit = {},
    private val hostname: String = "openroute",
) {
    class Udp(val src: Int, val srcPort: Int, val dst: Int, val dstPort: Int, val payload: ByteArray)

    enum class DhcpState { OFF, SELECTING, REQUESTING, BOUND, RENEWING }

    @Volatile var ip = 0
        private set

    @Volatile var prefixLength = 0
        private set

    @Volatile var gateway = 0
        private set

    /**
     * A router to use for off-link destinations instead of the one DHCP handed out (0 = use DHCP's). For a
     * mesh where the node that answers DHCP is not the one with the uplink: the router address a client is
     * given is whatever node answered first, not necessarily the base station.
     */
    @Volatile var gatewayOverride = 0

    @Volatile var dns = 0
        private set

    @Volatile var dhcpState = DhcpState.OFF
        private set

    val configured: Boolean get() = ip != 0

    /** Called with a description when an address is acquired. */
    @Volatile var onConfigured: ((String) -> Unit)? = null

    /**
     * Called each time the DHCP server grants or renews a lease (an ACK), with the lease as it stands from now; the
     * app keeps it so the next start can take the same address up at once (see [restoreLease]). Called inside the
     * stack's lock, so write it down and return.
     */
    @Volatile var onLease: ((Lease) -> Unit)? = null

    /**
     * Where IPv4 packets addressed to this host go when the stack does not deal with them itself: everything except
     * ICMP echo requests, replies to its own pings, DHCP, IGMP and UDP for a [listen]ed port. Whole packets, header
     * included. This is how the phone's own network stack gets TCP and UDP from the mesh. Called inside the stack's
     * lock, so hand the packet on and return.
     */
    @Volatile var ipSink: ((ByteArray) -> Unit)? = null

    private val counters = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    private fun count(name: String) = counters.computeIfAbsent(name) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()

    private class ArpEntry(val mac: ByteArray, val expiresMs: Long)

    private class Queued(val nextHop: Int, val packet: ByteArray, val deadlineMs: Long)

    private class PendingPing(val sentMs: Long, val deadlineMs: Long, val done: (Long?) -> Unit)

    private val arp = HashMap<Int, ArpEntry>()
    private val lastArpRequest = HashMap<Int, Long>()
    private val queued = ArrayList<Queued>()
    private val listeners = HashMap<Int, (Udp) -> Unit>()
    private val groups = HashSet<Int>()
    private val pings = HashMap<Int, PendingPing>() // key: id shl 16 or seq
    private val igmpQueue = ArrayList<Pair<Int, Long>>() // (group, when to report)
    private var ipId = random.nextInt(0x10000)
    private var pingSeq = 0

    // DHCP client state
    private var xid = 0
    private var serverId = 0
    private var offered = 0
    private var dhcpSentMs = 0L

    // --- self-assigned address -------------------------------------------------------------------------------
    // A mesh with no DHCP server in reach (the base switched off or out of range, two phones on their own) used to
    // leave the phones without any address, so they could not even talk to each other. After SELF_ASSIGN_AFTER_MS
    // without an answer the host takes an address of its own, in a range nothing else uses, checks with ARP that nobody
    // else holds it, and keeps asking DHCP in the background: the first lease that arrives replaces it. The address is
    // chosen the way an OpenMANET node chooses its own (see NodeAddressing): from the MAC, stepping past the addresses
    // and DHCP pools the other nodes have announced (neighbours, from alfred) and past any address ARP finds taken.
    private var discoveryStartMs = 0L
    private var selfProbe: SelfProbe? = null
    private val refused = ArrayList<PeerNode>()

    /** What the other nodes use (their addresses and DHCP pools), for the self-assigned address to keep clear of. */
    @Volatile var neighbours: () -> List<PeerNode> = { emptyList() }

    private class SelfProbe(val candidate: Int, var sent: Int = 0, var nextMs: Long = 0L)

    /** True while the address in use is one the host chose for itself because no DHCP server answered. */
    @Volatile var selfAssigned = false
        private set
    private var dhcpInterval = DHCP_RETRY_START_MS
    private var leaseEndMs = 0L
    private var renewAtMs = 0L

    // --- configuration ------------------------------------------------------------------------------------------

    @Synchronized
    fun configureStatic(address: Int, prefix: Int, gw: Int = 0) {
        dhcpState = DhcpState.OFF
        apply(address, prefix, gw, 0, "static")
    }

    @Synchronized
    fun startDhcp() {
        if (dhcpState != DhcpState.OFF && dhcpState != DhcpState.BOUND) return
        unconfigure()
        beginDiscovery()
    }

    /**
     * Takes up the address of a lease kept from an earlier run at once (RFC 2131 INIT-REBOOT), so the phone comes back
     * with the address it had, and asks the server in the background to confirm it: an ACK keeps it, a NAK discards
     * it and starts a discovery, and no answer keeps it until the lease runs out. False if the lease has run out or
     * the host already has an address.
     */
    @Synchronized
    fun restoreLease(l: Lease): Boolean {
        val now = nowMs()
        if (dhcpState != DhcpState.OFF || ip != 0 || l.remainingMs(now) <= 0) return false
        leaseEndMs = l.acquiredAtMs + l.seconds * 1000
        renewAtMs = leaseEndMs
        serverId = l.server
        apply(l.ip, l.prefix, l.router, l.dns, "restored, ${l.remainingMs(now) / 60_000} min of the lease left")
        dhcpState = DhcpState.RENEWING // the confirmation is a renewal request; see tick and onDhcp
        xid = random.nextInt()
        dhcpInterval = DHCP_RETRY_START_MS
        sendRequest(renewing = true)
        return true
    }

    /**
     * Asks for a lease again while the current address stays in use, so nothing drops while the answer is awaited
     * (unlike [startDhcp], which gives the address up first). A new address, if the server hands out another, is
     * applied when its ACK arrives.
     */
    @Synchronized
    fun rediscover() {
        if (dhcpState != DhcpState.BOUND) return
        beginDiscovery()
    }

    private fun apply(address: Int, prefix: Int, gw: Int, dnsServer: Int, how: String, self: Boolean = false) {
        val changed = address != ip
        selfAssigned = self
        ip = address; prefixLength = prefix; gateway = gw; dns = dnsServer
        val text = "${Inet.ipString(address)}/$prefix" +
            (if (gw != 0) " via ${Inet.ipString(gw)}" else "") + (if (dnsServer != 0) " dns ${Inet.ipString(dnsServer)}" else "") + " ($how)"
        log("host: address $text")
        if (changed) {
            // tell the neighbourhood who has the address (gratuitous ARP), which also refreshes bridges' tables
            sendArp(1, Inet.BROADCAST_MAC, ByteArray(6), address, address)
            groups.forEach { scheduleReports(it) } // groups joined before there was an address
        }
        onConfigured?.invoke(text)
    }

    private fun unconfigure() {
        ip = 0; prefixLength = 0; gateway = 0; dns = 0
        selfAssigned = false; selfProbe = null; refused.clear()
    }

    /** Joins a multicast group: frames for it are delivered, and (once we have an address) IGMP announces it. */
    @Synchronized
    fun joinGroup(group: Int) {
        if (groups.add(group)) scheduleReports(group)
    }

    @Synchronized
    fun leaveGroup(group: Int) {
        if (groups.remove(group)) {
            igmpQueue.removeAll { it.first == group }
            sendIgmp(IGMP_LEAVE, group)
        }
    }

    /** IGMPv2 (RFC 2236): an unsolicited report now-ish and once more a second later, as hosts do on joining. */
    private fun scheduleReports(group: Int) {
        if (ip == 0) return
        val now = nowMs()
        igmpQueue += group to now + random.nextInt(500)
        igmpQueue += group to now + 1000 + random.nextInt(500)
    }

    @Synchronized fun listen(port: Int, handler: (Udp) -> Unit) { listeners[port] = handler }

    // --- clock --------------------------------------------------------------------------------------------------

    @Synchronized
    fun tick() {
        val now = nowMs()
        when (dhcpState) {
            DhcpState.SELECTING, DhcpState.REQUESTING -> if (now - dhcpSentMs >= dhcpInterval) {
                dhcpInterval = minOf(dhcpInterval * 2, DHCP_RETRY_MAX_MS)
                if (dhcpState == DhcpState.REQUESTING) beginDiscovery() else sendDiscover()
            }
            DhcpState.BOUND -> if (now >= renewAtMs) {
                dhcpState = DhcpState.RENEWING
                xid = random.nextInt()
                dhcpInterval = DHCP_RETRY_START_MS
                sendRequest(renewing = true)
            }
            DhcpState.RENEWING -> {
                if (now >= leaseEndMs) {
                    log("host: lease expired")
                    unconfigure()
                    beginDiscovery()
                } else if (now - dhcpSentMs >= dhcpInterval) {
                    dhcpInterval = minOf(dhcpInterval * 2, DHCP_RETRY_MAX_MS)
                    sendRequest(renewing = true)
                }
            }
            DhcpState.OFF -> Unit
        }
        tickSelfAddress(now)
        val due = igmpQueue.iterator()
        while (due.hasNext()) {
            val (group, at) = due.next()
            if (at <= now) { due.remove(); if (group in groups) sendIgmp(IGMP_REPORT, group) }
        }
        arp.values.removeAll { it.expiresMs <= now }
        queued.removeAll { (it.deadlineMs <= now).also { dead -> if (dead) count("tx.arp.timeout") } }
        val it = pings.iterator()
        while (it.hasNext()) {
            val (_, p) = it.next()
            if (p.deadlineMs <= now) { it.remove(); p.done(null) }
        }
    }

    /** The self-assigned address: wait for DHCP, pick a candidate, probe it with ARP, take it if nobody objects. */
    private fun tickSelfAddress(now: Long) {
        // only while a discovery is under way and nothing has been configured: an offer or a lease ends it
        if (dhcpState != DhcpState.SELECTING || ip != 0) { selfProbe = null; return }
        val p = selfProbe
        if (p == null) {
            if (now - discoveryStartMs >= SELF_ASSIGN_AFTER_MS) {
                val candidate = selfAddress(mac, neighbours() + refused)
                log("host: no DHCP answer in ${SELF_ASSIGN_AFTER_MS / 1000} s; checking ${Inet.ipString(candidate)} for a self-assigned address")
                selfProbe = SelfProbe(candidate, nextMs = now)
            }
        } else if (now >= p.nextMs) {
            if (p.sent < SELF_PROBES) {
                sendArp(1, Inet.BROADCAST_MAC, ByteArray(6), 0, p.candidate) // an ARP probe: nobody's address as sender
                p.sent++
                p.nextMs = now + SELF_PROBE_GAP_MS
            } else {
                selfProbe = null
                apply(p.candidate, 16, 0, 0, "self-assigned: no DHCP server answered", self = true)
            }
        }
    }

    /** Somebody else uses (or is probing for) the address under test: try the next candidate. */
    private fun selfProbeConflict(senderMac: ByteArray, senderIp: Int, targetIp: Int, op: Int) {
        val p = selfProbe ?: return
        if (senderMac.contentEquals(mac)) return // our own frame flooded back
        val claimed = senderIp == p.candidate || (op == 1 && senderIp == 0 && targetIp == p.candidate)
        if (!claimed) return
        refused += PeerNode("", ip = Inet.ipString(p.candidate))
        val next = selfAddress(mac, neighbours() + refused)
        log("host: ${Inet.ipString(p.candidate)} is taken; trying ${Inet.ipString(next)}")
        selfProbe = SelfProbe(next, nextMs = nowMs())
    }

    // --- receive ------------------------------------------------------------------------------------------------

    /** An Ethernet frame delivered by the mesh node for this host. */
    @Synchronized
    fun onEthernet(f: ByteArray) {
        if (f.size < Inet.ETH_HLEN) return
        when (Inet.u16(f, 12)) {
            Inet.ETH_ARP -> onArp(f)
            Inet.ETH_IPV4 -> onIpv4(f)
            else -> count("rx.ethertype.%04x".format(Inet.u16(f, 12)))
        }
    }

    private fun onArp(f: ByteArray) {
        if (f.size < Inet.ETH_HLEN + 28) return
        val o = Inet.ETH_HLEN
        if (Inet.u16(f, o) != 1 || Inet.u16(f, o + 2) != Inet.ETH_IPV4 || Inet.u8(f, o + 4) != 6 || Inet.u8(f, o + 5) != 4) return
        val op = Inet.u16(f, o + 6)
        val senderMac = f.copyOfRange(o + 8, o + 14)
        val senderIp = Inet.i32(f, o + 14)
        val targetIp = Inet.i32(f, o + 24)
        count("rx.arp")
        selfProbeConflict(senderMac, senderIp, targetIp, op)
        if (senderIp != 0 && ip != 0 && sameSubnet(senderIp)) learn(senderIp, senderMac)
        if (op == 1 && ip != 0 && targetIp == ip) {
            sendArp(2, senderMac, senderMac, ip, senderIp)
            count("tx.arp.reply")
        }
    }

    private fun onIpv4(f: ByteArray) {
        if (f.size < Inet.ETH_HLEN + Inet.IPV4_HLEN) return
        val o = Inet.ETH_HLEN
        val ihl = (Inet.u8(f, o) and 0xF) * 4
        if (Inet.u8(f, o) shr 4 != 4 || ihl < Inet.IPV4_HLEN || f.size < o + ihl) { count("rx.ip.bad"); return }
        val total = Inet.u16(f, o + 2)
        if (total < ihl || o + total > f.size) { count("rx.ip.bad"); return }
        if (Inet.checksum(f, o, ihl) != 0) { count("rx.ip.badchecksum"); return }
        if (Inet.u16(f, o + 6) and 0x3FFF != 0) { count("rx.ip.fragment.dropped"); return }
        val proto = Inet.u8(f, o + 9)
        val src = Inet.i32(f, o + 12)
        val dst = Inet.i32(f, o + 16)
        val forUs = (ip != 0 && dst == ip) || dst == Inet.LIMITED_BROADCAST || (ip != 0 && dst == subnetBroadcast()) ||
            (Inet.isMulticast(dst) && (dst in groups || dst == Inet.ALL_HOSTS))
        // a DHCP reply can reach us before we have an address: it is addressed to our hardware address
        val payload = f.copyOfRange(o + ihl, o + total)
        if (!forUs && !(ip == 0 && proto == Inet.PROTO_UDP)) { count("rx.ip.notforus"); return }
        count("rx.ip")
        if (ip != 0 && src != 0 && sameSubnet(src) && !Inet.isMulticast(src)) learn(src, f.copyOfRange(6, 12))
        // a group we joined for the phone's apps: they get every datagram, whatever listens here too
        if (Inet.isMulticast(dst) && dst in groups) {
            ipSink?.let { count("rx.bridge.group"); it(f.copyOfRange(o, o + total)) }
        }
        val consumed = when (proto) {
            Inet.PROTO_ICMP -> onIcmp(src, dst, payload)
            Inet.PROTO_UDP -> onUdp(src, dst, payload)
            Inet.PROTO_IGMP -> { onIgmp(payload); true }
            else -> false
        }
        if (consumed) return
        val sink = ipSink
        if (sink != null && ip != 0 && dst == ip) {
            count("rx.bridge")
            sink(f.copyOfRange(o, o + total))
        } else if (proto != Inet.PROTO_ICMP && proto != Inet.PROTO_UDP) {
            count("rx.ip.proto.${proto}")
        }
    }

    /** A membership query makes us report the groups it asks about, after a random delay so hosts do not collide. */
    private fun onIgmp(p: ByteArray) {
        if (p.size < 8 || Inet.checksum(p, 0, 8) != 0) { count("rx.igmp.bad"); return }
        if (Inet.u8(p, 0) != IGMP_QUERY) { count("rx.igmp.other"); return }
        count("rx.igmp.query")
        val group = Inet.i32(p, 4)
        val maxMs = (if (Inet.u8(p, 1) == 0) 100 else Inet.u8(p, 1)) * 100L // tenths of a second; 0 is IGMPv1's 10 s
        val now = nowMs()
        for (g in if (group == 0) groups.toList() else listOf(group).filter { it in groups }) {
            val at = now + (random.nextDouble() * maxMs).toLong()
            igmpQueue.removeAll { it.first == g && it.second > at }
            igmpQueue += g to at
        }
    }

    private fun sendIgmp(type: Int, group: Int) {
        if (ip == 0) return
        val m = ByteArray(8)
        m[0] = type.toByte()
        Inet.put32(m, 4, group)
        Inet.put16(m, 2, Inet.checksum(m, 0, 8))
        val dst = if (type == IGMP_LEAVE) Inet.ALL_ROUTERS else group
        emit(Inet.multicastMac(dst), Inet.ipv4(ip, dst, Inet.PROTO_IGMP, 1, nextIpId(), m, Inet.ROUTER_ALERT))
        count("tx.igmp.${if (type == IGMP_REPORT) "report" else "leave"}")
    }

    /** Returns true when the message is dealt with here; false leaves it for [ipSink] (replies to the bridge's pings, errors). */
    private fun onIcmp(src: Int, dst: Int, p: ByteArray): Boolean {
        if (p.size < 8 || Inet.checksum(p, 0, p.size) != 0) { count("rx.icmp.bad"); return true }
        when (Inet.u8(p, 0)) {
            8 -> { // echo request
                if (dst == ip) {
                    count("rx.icmp.echo")
                    val reply = p.copyOf()
                    reply[0] = 0
                    Inet.put16(reply, 2, 0)
                    Inet.put16(reply, 2, Inet.checksum(reply, 0, reply.size))
                    sendIp(src, Inet.PROTO_ICMP, 64, reply)
                    count("tx.icmp.reply")
                }
                return true
            }
            0 -> { // echo reply: ours if we asked, else the bridge's
                val key = (Inet.u16(p, 4) shl 16) or Inet.u16(p, 6)
                val ping = pings.remove(key) ?: return false
                count("rx.icmp.reply")
                ping.done(nowMs() - ping.sentMs)
                return true
            }
            else -> { count("rx.icmp.other"); return false }
        }
    }

    /** Returns true when the datagram is dealt with here; false leaves it for [ipSink] (no [listen]er for the port). */
    private fun onUdp(src: Int, dst: Int, p: ByteArray): Boolean {
        if (p.size < Inet.UDP_HLEN) return true
        val sport = Inet.u16(p, 0)
        val dport = Inet.u16(p, 2)
        val len = Inet.u16(p, 4)
        if (len < Inet.UDP_HLEN || len > p.size) { count("rx.udp.bad"); return true }
        val data = p.copyOfRange(Inet.UDP_HLEN, len)
        count("rx.udp")
        if (sport == DHCP_SERVER_PORT && dport == DHCP_CLIENT_PORT) { onDhcp(data); return true }
        val forUs = (ip != 0 && dst == ip) || dst == Inet.LIMITED_BROADCAST || (Inet.isMulticast(dst) && dst in groups) ||
            (ip != 0 && dst == subnetBroadcast())
        if (!forUs) return true
        val h = listeners[dport]
        if (h == null) { count("rx.udp.noport"); return false }
        h(Udp(src, sport, dst, dport, data))
        return true
    }

    // --- sending ------------------------------------------------------------------------------------------------

    /** Sends [payload] as UDP from [srcPort]; multicast and broadcast go out with the matching link addresses. */
    @Synchronized
    fun sendUdp(dst: Int, dstPort: Int, srcPort: Int, payload: ByteArray, ttl: Int = if (Inet.isMulticast(dst)) 1 else 64): Boolean {
        if (ip == 0) { count("tx.noaddress"); return false }
        return sendIp(dst, Inet.PROTO_UDP, ttl, Inet.udp(ip, dst, srcPort, dstPort, payload))
    }

    /** Sends an ICMP echo request and calls [done] with the round trip in ms, or null after [timeoutMs]. */
    @Synchronized
    fun ping(dst: Int, size: Int = 32, timeoutMs: Long = 3000, done: (Long?) -> Unit): Boolean {
        if (ip == 0) { count("tx.noaddress"); done(null); return false }
        val id = random.nextInt(0x10000)
        val seq = ++pingSeq and 0xFFFF
        val msg = ByteArray(8 + size)
        msg[0] = 8
        Inet.put16(msg, 4, id); Inet.put16(msg, 6, seq)
        for (i in 0 until size) msg[8 + i] = (i and 0xFF).toByte()
        Inet.put16(msg, 2, Inet.checksum(msg, 0, msg.size))
        val now = nowMs()
        pings[(id shl 16) or seq] = PendingPing(now, now + timeoutMs, done)
        count("tx.icmp.echo")
        return sendIp(dst, Inet.PROTO_ICMP, 64, msg)
    }

    /**
     * Sends an IPv4 packet built elsewhere (the phone's network stack, see [ipSink]) toward the mesh; the next hop and
     * its hardware address are worked out here. The packet must carry this host's own address as its source: it was
     * built for it, and one that is not is dropped rather than sent as someone else.
     */
    @Synchronized
    fun sendPacket(packet: ByteArray): Boolean {
        if (ip == 0) { count("tx.noaddress"); return false }
        if (packet.size < Inet.IPV4_HLEN || Inet.u8(packet, 0) shr 4 != 4 || Inet.u16(packet, 2) != packet.size) {
            count("tx.bridge.bad"); return false
        }
        if (Inet.i32(packet, 12) != ip) { count("tx.bridge.badsource"); return false }
        count("tx.bridge")
        return route(Inet.i32(packet, 16), packet)
    }

    private fun sendIp(dst: Int, proto: Int, ttl: Int, payload: ByteArray): Boolean {
        val src = if (ip != 0) ip else 0
        val packet = Inet.ipv4(src, dst, proto, ttl, nextIpId(), payload)
        return route(dst, packet)
    }

    private fun route(dst: Int, packet: ByteArray): Boolean {
        val dstMac: ByteArray = when {
            dst == Inet.LIMITED_BROADCAST || (ip != 0 && dst == subnetBroadcast()) -> Inet.BROADCAST_MAC
            Inet.isMulticast(dst) -> Inet.multicastMac(dst)
            else -> {
                val nextHop = if (sameSubnet(dst)) dst else gatewayOverride.takeIf { it != 0 } ?: gateway
                if (nextHop == 0) { count("tx.noroute"); return false }
                val e = arp[nextHop]
                if (e == null) {
                    if (queued.size >= MAX_QUEUED) queued.removeAt(0)
                    queued += Queued(nextHop, packet, nowMs() + ARP_WAIT_MS)
                    requestArp(nextHop)
                    return true
                }
                e.mac
            }
        }
        return emit(dstMac, packet)
    }

    private fun emit(dstMac: ByteArray, ipPacket: ByteArray): Boolean {
        count("tx.ip")
        return transmit(Inet.ethernet(dstMac, mac, Inet.ETH_IPV4, ipPacket))
    }

    private fun learn(addr: Int, m: ByteArray) {
        arp[addr] = ArpEntry(m.copyOf(), nowMs() + ARP_TTL_MS)
        val it = queued.iterator()
        while (it.hasNext()) {
            val q = it.next()
            if (q.nextHop == addr) { it.remove(); emit(m, q.packet) }
        }
    }

    private fun requestArp(target: Int) {
        val now = nowMs()
        if (now - (lastArpRequest[target] ?: Long.MIN_VALUE / 2) < ARP_REQUEST_GAP_MS) return
        lastArpRequest[target] = now
        sendArp(1, Inet.BROADCAST_MAC, ByteArray(6), ip, target)
        count("tx.arp.request")
    }

    private fun sendArp(op: Int, dstMac: ByteArray, targetMac: ByteArray, senderIp: Int, targetIp: Int) {
        val a = ByteArray(28)
        Inet.put16(a, 0, 1); Inet.put16(a, 2, Inet.ETH_IPV4); a[4] = 6; a[5] = 4; Inet.put16(a, 6, op)
        mac.copyInto(a, 8); Inet.put32(a, 14, senderIp)
        targetMac.copyInto(a, 18); Inet.put32(a, 24, targetIp)
        transmit(Inet.ethernet(dstMac, mac, Inet.ETH_ARP, a))
    }

    private fun sameSubnet(a: Int): Boolean = ip != 0 && prefixLength > 0 && (a and Inet.mask(prefixLength)) == (ip and Inet.mask(prefixLength))

    private fun subnetBroadcast(): Int = ip or Inet.mask(prefixLength).inv()

    private fun nextIpId(): Int { ipId = (ipId + 1) and 0xFFFF; return ipId }

    // --- DHCP client --------------------------------------------------------------------------------------------

    private fun beginDiscovery() {
        dhcpState = DhcpState.SELECTING
        discoveryStartMs = nowMs()
        xid = random.nextInt()
        dhcpInterval = DHCP_RETRY_START_MS
        offered = 0; serverId = 0
        sendDiscover()
    }

    private fun sendDiscover() {
        dhcpSentMs = nowMs()
        sendDhcp(1, ciaddr = 0, requested = 0, server = 0)
        count("tx.dhcp.discover")
    }

    private fun sendRequest(renewing: Boolean) {
        dhcpSentMs = nowMs()
        if (renewing) sendDhcp(3, ciaddr = ip, requested = 0, server = 0)
        else sendDhcp(3, ciaddr = 0, requested = offered, server = serverId)
        count("tx.dhcp.request")
    }

    private fun sendDhcp(type: Int, ciaddr: Int, requested: Int, server: Int) {
        val opts = ByteArrayOutputStream()
        fun opt(code: Int, vararg v: Int) { opts.write(code); opts.write(v.size); v.forEach { opts.write(it) } }
        opt(53, type)
        opts.write(61); opts.write(7); opts.write(1); opts.write(mac)
        opts.write(12); opts.write(hostname.length); opts.write(hostname.toByteArray())
        if (requested != 0) { opts.write(50); opts.write(4); for (s in intArrayOf(24, 16, 8, 0)) opts.write((requested ushr s) and 0xFF) }
        if (server != 0) { opts.write(54); opts.write(4); for (s in intArrayOf(24, 16, 8, 0)) opts.write((server ushr s) and 0xFF) }
        opt(55, 1, 3, 6, 15, 28, 51, 54)
        opts.write(255)
        val m = ByteArray(maxOf(300, 240 + opts.size()))
        m[0] = 1; m[1] = 1; m[2] = 6
        Inet.put32(m, 4, xid)
        Inet.put16(m, 10, 0x8000) // ask for a broadcast reply: the sender may not know a path to us yet
        Inet.put32(m, 12, ciaddr)
        mac.copyInto(m, 28)
        Inet.put32(m, 236, DHCP_COOKIE)
        opts.toByteArray().copyInto(m, 240)
        val src = if (ciaddr != 0) ciaddr else 0
        val udp = Inet.udp(src, Inet.LIMITED_BROADCAST, DHCP_CLIENT_PORT, DHCP_SERVER_PORT, m)
        val pkt = Inet.ipv4(src, Inet.LIMITED_BROADCAST, Inet.PROTO_UDP, 64, nextIpId(), udp)
        emit(Inet.BROADCAST_MAC, pkt)
    }

    private fun onDhcp(m: ByteArray) {
        if (dhcpState == DhcpState.OFF || dhcpState == DhcpState.BOUND) return
        if (m.size < 241 || Inet.u8(m, 0) != 2 || Inet.i32(m, 236) != DHCP_COOKIE || Inet.i32(m, 4) != xid) return
        if (!m.copyOfRange(28, 34).contentEquals(mac)) return
        val yiaddr = Inet.i32(m, 16)
        var type = 0; var mask = 0; var router = 0; var dnsServer = 0; var lease = 0L; var server = 0
        var o = 240
        while (o < m.size) {
            val code = Inet.u8(m, o)
            if (code == 255) break
            if (code == 0) { o++; continue }
            if (o + 1 >= m.size) break
            val len = Inet.u8(m, o + 1)
            if (o + 2 + len > m.size) break
            when (code) {
                53 -> type = Inet.u8(m, o + 2)
                1 -> if (len >= 4) mask = Inet.i32(m, o + 2)
                3 -> if (len >= 4) router = Inet.i32(m, o + 2)
                6 -> if (len >= 4) dnsServer = Inet.i32(m, o + 2)
                51 -> if (len >= 4) lease = Inet.i32(m, o + 2).toLong() and 0xFFFFFFFFL
                54 -> if (len >= 4) server = Inet.i32(m, o + 2)
            }
            o += 2 + len
        }
        count("rx.dhcp.$type")
        when {
            type == 2 && dhcpState == DhcpState.SELECTING && yiaddr != 0 -> {
                offered = yiaddr; serverId = server
                log("host: DHCP offer ${Inet.ipString(yiaddr)} from ${Inet.ipString(server)}")
                dhcpState = DhcpState.REQUESTING
                dhcpInterval = DHCP_RETRY_START_MS
                sendRequest(renewing = false)
            }
            type == 5 && (dhcpState == DhcpState.REQUESTING || dhcpState == DhcpState.RENEWING) && yiaddr != 0 -> {
                val seconds = if (lease == 0L || lease == 0xFFFFFFFFL) 86_400L else lease
                val now = nowMs()
                leaseEndMs = now + seconds * 1000
                renewAtMs = now + seconds * 500
                dhcpState = DhcpState.BOUND
                val prefix = if (mask != 0) Inet.prefixOf(mask) else 24
                if (yiaddr != ip) apply(yiaddr, prefix, router, dnsServer, "DHCP, lease ${seconds}s")
                else { gateway = router; dns = dnsServer; selfAssigned = false }
                onLease?.invoke(Lease(yiaddr, prefix, router, dnsServer, server, seconds, now))
            }
            type == 6 -> { // NAK
                log("host: DHCP refused the address")
                unconfigure()
                beginDiscovery()
            }
        }
    }

    // --- introspection ------------------------------------------------------------------------------------------

    @Synchronized
    fun describe(): String =
        "host[ip=${if (ip != 0) Inet.ipString(ip) + "/" + prefixLength else "-"} dhcp=$dhcpState arp=${arp.size} " +
            counters.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${it.value.get()}" } + "]"

    @Synchronized fun arpEntries(): Map<String, String> = arp.entries.associate { Inet.ipString(it.key) to Inet.macString(it.value.mac) }

    companion object {
        const val DHCP_SERVER_PORT = 67
        const val DHCP_CLIENT_PORT = 68
        private const val DHCP_COOKIE = 0x63825363
        private const val IGMP_QUERY = 0x11
        private const val IGMP_REPORT = 0x16 // IGMPv2 membership report
        private const val IGMP_LEAVE = 0x17
        private const val DHCP_RETRY_START_MS = 3_000L
        private const val DHCP_RETRY_MAX_MS = 12_000L

        /** How long a discovery goes unanswered before the host takes an address of its own. */
        const val SELF_ASSIGN_AFTER_MS = 20_000L
        private const val SELF_PROBES = 3
        private const val SELF_PROBE_GAP_MS = 500L

        /**
         * The address a host gives itself, from its MAC, the way an OpenMANET node does ([NodeAddressing.staticIpFor]):
         * the same MAC with nobody else about always gets the same address, so a restart comes back to it; an address
         * or DHCP pool in [taken] is stepped over.
         */
        fun selfAddress(mac: ByteArray, taken: List<PeerNode> = emptyList()): Int =
            Inet.ip(NodeAddressing.staticIpFor(mac, taken) ?: NodeAddressing.slotIp(0))
        private const val ARP_TTL_MS = 120_000L
        private const val ARP_WAIT_MS = 3_000L
        private const val ARP_REQUEST_GAP_MS = 1_000L
        private const val MAX_QUEUED = 16
    }
}
