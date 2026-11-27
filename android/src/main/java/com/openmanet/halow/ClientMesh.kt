// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.net.LinkProperties
import android.net.Network
import android.os.Build
import com.openmanet.halow.core.mesh.ClientTopology
import com.openmanet.halow.core.mesh.LinkHealth
import com.openmanet.halow.core.mesh.MeshLinkStatus
import com.openmanet.halow.core.openmanet.AlfredNode
import com.openmanet.halow.core.openmanet.NodeRecord
import com.tailscale.ipn.mesh.MeshProbe
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The Network screens for a phone that reaches the mesh through a Wi-Fi or Ethernet link to an OpenMANET node (Heltec HD01,
 * Raspberry Pi), instead of through the LongWave dongle. The phone has no radio of its own then, so what it can show is what
 * the nodes publish: it reads their alfred records (the same ones the LongWave phone reads, listen and ask only, nothing is
 * published) and checks that each answers a ping every 15 s. [ClientTopology] turns that into the nodes and links.
 *
 * Driven by MeshRouter through [sync]: given the mesh network while the link is up, null when it is not.
 */
object ClientMesh {
  private const val PING_INTERVAL_MS = 15_000L
  private const val PING_TIMEOUT_MS = 1_200

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _state = MutableStateFlow(MeshController.State())

  /** In the shape the Network screens already read ([MeshController.State]); idle (STOPPED) while no such link is up. */
  val state: StateFlow<MeshController.State> = _state

  private var network: Network? = null
  private var job: Job? = null
  @Volatile private var props: LinkProperties? = null

  @Synchronized
  fun sync(net: Network?, lp: LinkProperties?) {
    props = lp
    val ifName = lp?.interfaceName
    if (net == null || ifName == null) {
      if (job != null) stop()
      return
    }
    if (net == network && job?.isActive == true) return
    stop()
    network = net
    job = scope.launch { run(net, ifName) }
  }

  private fun stop() {
    job?.cancel()
    job = null
    network = null
    _state.value = MeshController.State()
  }

  private suspend fun run(net: Network, ifName: String) {
    val transport = SocketUdp6(net, ifName, HaLowLog::line)
    // a locally administered address of our own: only used to tell our records from the others', and nothing is published
    val mac = ByteArray(6).also { java.util.Random().nextBytes(it); it[0] = ((it[0].toInt() and 0xFC) or 0x02).toByte() }
    val alfred = AlfredNode(transport, mac, log = HaLowLog::line)
    alfred.publishing = false
    alfred.start()
    HaLowLog.line("client mesh: reading node records over $ifName")
    val startedMs = System.currentTimeMillis()
    val firstAsked = ConcurrentHashMap<String, Long>()
    val lastOk = ConcurrentHashMap<String, Pair<Long, Long>>() // address -> (when, round trip)
    var lastPing = 0L
    try {
      while (scope.isActive && job?.isActive != false) {
        val now = System.currentTimeMillis()
        alfred.tick()
        val peers = alfred.peers()
        val hub = hubAddress(props)
        // the node at the gateway address is worth showing even before its record has arrived
        val records: List<NodeRecord> =
            if (hub != null && peers.none { it.ipaddr == hub }) peers + NodeRecord("", "node $hub", hub) else peers
        val addresses = records.map { it.ipaddr }.filter { it.isNotBlank() }.distinct()
        if (now - lastPing >= PING_INTERVAL_MS) {
          lastPing = now
          coroutineScope {
            addresses.map { ip ->
              async {
                firstAsked.putIfAbsent(ip, now)
                MeshProbe.ping(net, ip, PING_TIMEOUT_MS)?.let { lastOk[ip] = now to it }
              }
            }.awaitAll()
          }
        }
        val reach =
            addresses.associateWith { ip ->
              val ok = lastOk[ip]
              ClientTopology.Reach(ok?.second, now - (ok?.first ?: firstAsked[ip] ?: now))
            }
        val (nodes, links) =
            ClientTopology.build(
                records.map { if (it.mac.isBlank()) it.copy(mac = syntheticMac(it.ipaddr)) else it },
                alfred.gateways(),
                reach,
                hub,
            )
        val up = nodes.count { it.health != LinkHealth.LOST }
        val v4 = props?.linkAddresses?.firstOrNull { it.address is Inet4Address }
        _state.value =
            MeshController.State(
                phase = MeshController.Phase.RUNNING,
                address = v4?.address?.hostAddress,
                prefixLength = v4?.prefixLength ?: 0,
                nodes = up,
                kind =
                    when {
                      up > 0 -> MeshLinkStatus.Kind.CONNECTED
                      now - startedMs < MeshLinkStatus.LOOKING_MS -> MeshLinkStatus.Kind.LOOKING
                      else -> MeshLinkStatus.Kind.NO_PEERS
                    },
                topology = nodes,
                links = links,
                stats = alfred.describe(),
            )
        delay(1_000)
      }
    } finally {
      transport.close()
    }
  }

  /** The node this phone is attached to: the link's gateway, else the DHCP server (a mesh node hands out the addresses). */
  private fun hubAddress(lp: LinkProperties?): String? {
    if (lp == null) return null
    lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress?.let { return it }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) lp.dhcpServerAddress?.hostAddress?.let { return it }
    return null
  }

  /** A stable identifier for a node whose record has not arrived (only its address is known). */
  private fun syntheticMac(ip: String) = "ip:$ip"
}
