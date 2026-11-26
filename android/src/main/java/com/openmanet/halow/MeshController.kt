// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import android.net.LocalServerSocket
import android.net.LocalSocket
import com.openmanet.halow.core.batman.BatmanNode
import com.openmanet.halow.core.batman.MeshVifTransport
import com.openmanet.halow.core.mesh.AutoStart
import com.openmanet.halow.core.mesh.MeshData
import com.openmanet.halow.core.mesh.MeshLinkStatus
import com.openmanet.halow.core.mesh.MeshLink
import com.openmanet.halow.core.mesh.MeshNode
import com.openmanet.halow.core.mesh.MeshTopology
import com.openmanet.halow.core.mesh.MeshVif
import com.openmanet.halow.core.mesh.WpasBridgeServer
import com.openmanet.halow.core.net.Cot
import com.openmanet.halow.core.net.HostStack
import com.openmanet.halow.core.net.Inet
import com.openmanet.halow.core.net.Ipv6Host
import com.openmanet.halow.core.net.LeaseRefresh
import com.openmanet.halow.core.openmanet.AlfredNode
import com.openmanet.halow.core.openmanet.BatmanNeighbor
import com.openmanet.halow.core.openmanet.NeighborReport
import com.openmanet.halow.core.openmanet.NodeAddressing
import com.openmanet.halow.core.openmanet.RadioNeighbor
import com.openmanet.halow.core.openmanet.NodeRecord
import com.openmanet.halow.core.net.TakGateway
import com.openmanet.halow.core.profile.Addressing
import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.profile.WpaConfig
import com.openmanet.halow.core.usb.MorseUsbException
import com.tailscale.ipn.App
import com.tailscale.ipn.BuildConfig
import com.tailscale.ipn.mesh.MeshRouter
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs the active mesh profile: a [MeshVif] on the booted radio, wpa_supplicant (Morse's hostap
 * fork, which owns SAE, AMPE and the peer-link state machine) as a child process, and the bridge
 * between them.
 *
 * Secrets: the SAE password exists in memory, and in the supplicant's configuration file for the
 * moment it takes wpa_supplicant to read it (an owner-only file in app-private storage, deleted
 * when the bridge connects, which wpa_supplicant's driver only does after it has parsed the file).
 * Its output is filtered before it reaches the log.
 */
object MeshController {
  enum class Phase {
    STOPPED,
    STARTING,
    RUNNING,
    FAILED,
  }

  data class State(
      val phase: Phase = Phase.STOPPED,
      val profile: String? = null,
      val detail: String? = null,
      val stats: String? = null,
      val peers: List<String> = emptyList(),
      /** The phone's IPv4 address on the mesh once it has one (DHCP or static), and its prefix length. */
      val address: String? = null,
      val prefixLength: Int = 0,
      /** The address was chosen by the phone itself because no DHCP server answered (it keeps asking). */
      val selfAssigned: Boolean = false,
      /** Nodes the mesh can reach right now, directly or through others (not just the ones the radio is linked to). */
      val nodes: Int = 0,
      /** What the mesh is doing in plain terms: off, starting, looking, no peers found, connected... (MeshLinkStatus). */
      val kind: MeshLinkStatus.Kind = MeshLinkStatus.Kind.OFF,
      /** Every other node the mesh knows, with its name, address, link health and hops (for the Network screens). */
      val topology: List<MeshNode> = emptyList(),
      /** The links between this node and the others and among the others (the Network graph); see MeshTopology.links. */
      val links: List<MeshLink> = emptyList(),
      /** The power the radio transmits at now, in dBm (null until the mesh has set it). */
      val txDbm: Int? = null,
      /** The channel in words, e.g. "US ch46 · 925.0 MHz · 2 MHz". */
      val channelText: String? = null,
      /** This node's own name as the other nodes see it. */
      val selfName: String? = null,
      /** This node's own address on the mesh (same as [address] once it has one). */
      val selfMac: String? = null,
  )

  /** Preference (in MeshRouter's file) that turns on the loopback TAK gateway, a fallback. */
  const val PREF_TAK_GATEWAY = "tak_gateway"

  private const val BINARY = "libwpas_halow.so"
  private const val IFNAME = "halow0"

  private val _state = MutableStateFlow(State())
  val state: StateFlow<State> = _state

  /**
   * When the mesh starts by itself (see [AutoStart]); the router polls it. [stop] records that the
   * person stopped the mesh on purpose, [start] clears it.
   */
  val autoStart = AutoStart()

  // An exception that escapes a mesh task (the usual one: the USB layer's "device detached" when
  // the dongle is pulled under a running mesh) must not take the whole app down; onRadioLost()
  // does the clean-up.
  private val scope =
      CoroutineScope(
          SupervisorJob() +
              Dispatchers.IO +
              CoroutineExceptionHandler { _, e ->
                HaLowLog.line("mesh: background task stopped: ${e.message ?: e}")
                // a USB transfer that failed or came back short: see whether the chip has hung (restarts the radio if so)
                if (e is MorseUsbException) HaLow.onBusError(e.message ?: e.toString())
              }
      )

  private class Run(
      val profile: MeshProfile,
      val vif: MeshVif,
      val node: BatmanNode,
      val host: HostStack,
      val socket: LocalServerSocket,
      val conf: File,
  ) {
    /**
     * Work for the batman thread: the node and the host stack call into each other, so everything
     * that touches them from outside (debug commands, later the UI) is run there, in order.
     */
    val commands = Channel<() -> Unit>(Channel.UNLIMITED)

    /**
     * IPv4 packets from the phone's apps (through the VPN's packet pipe), on their way to the mesh.
     * Bounded, dropping the oldest, like any congested link: TCP resends, and a flood of UDP cannot
     * pile up in memory.
     */
    val egress = Channel<ByteArray>(512, BufferOverflow.DROP_OLDEST)
    var addressingStarted = false

    /** Where this profile's last DHCP lease is kept, and whether the kept one has been tried yet this run. */
    var leaseFile: File? = null
    var restoreTried = false

    /** Asks for the address again through the gateway if it turns up after the lease was taken (see LeaseRefresh). */
    var refresh = LeaseRefresh()
    val saSeen = HashSet<String>()
    @Volatile var gateway: TakGateway? = null

    /**
     * The phone as a node of an OpenMANET mesh: IPv6 link-local (for alfred, the mesh's data sharing) and the alfred
     * client that sees the other nodes and, if [NodeSettings.publish] is on, announces this one.
     */
    val ipv6 = Ipv6Host(host.mac, node::sendEthernet, log = HaLowLog::line)
    val alfred = AlfredNode(ipv6, host.mac, log = HaLowLog::line)
    var lastNodeTickMs = 0L
    var lastAnnounceMs = 0L
    var lastNodeLogMs = 0L

    /** Since when the phone has had nobody in radio range and no node reachable (0: it has someone now). */
    @Volatile var aloneSinceMs = 0L

    /** The channel in words, worked out when the mesh starts (e.g. "US ch46 · 925.0 MHz · 2 MHz"). */
    @Volatile var channelText: String? = null

    /**
     * Data frames from the radio. They arrive on the thread that holds the radio's queue lock, and
     * the batman node sends (taking that lock) while holding its own: handing frames over through
     * this queue keeps the receive thread from ever waiting on the node.
     */
    val frames = Channel<MeshData.Frame>(256, BufferOverflow.DROP_OLDEST)
    @Volatile var process: Process? = null
    @Volatile var stopping = false

    /** The power the radio was running at once the mesh joined, in dBm (null until it has). */
    @Volatile var appliedTxDbm: Double? = null
    val peers = ConcurrentHashMap.newKeySet<String>()
  }

  @Volatile private var run: Run? = null

  /**
   * Where IPv4 packets from the mesh for the phone go: the VPN's packet pipe (set by MeshRouter
   * while the LongWave link is selected). Runs on the mesh thread, so it must hand the packet over
   * and return.
   */
  @Volatile var packetSink: ((ByteArray) -> Unit)? = null

  /**
   * An IPv4 packet from the phone's apps for the mesh, source address the phone's own. Safe from
   * any thread; dropped when the mesh is not running or the queue is full.
   */
  fun sendPacket(packet: ByteArray) {
    run?.egress?.trySend(packet)
  }

  /** Why the active profile cannot be started right now, or null. */
  fun blocker(): String? {
    val p = HaLowProfiles.active() ?: return "Choose or create a mesh profile first."
    p.validate().firstOrNull()?.let {
      return "Profile '${p.name}': $it"
    }
    if (HaLowProfiles.password(p.id) == null)
        return "Profile '${p.name}' has no SAE password saved."
    HaLow.meshBlocker()?.let {
      return it
    }
    val booted = HaLow.bootedCountry
    if (booted != null && !booted.equals(p.country, ignoreCase = true)) {
      return "The radio booted with regulatory country $booted but the profile uses ${p.country.uppercase()}; boot the radio again."
    }
    if (!binary().isFile)
        return "wpa_supplicant is not packaged in this build (run android/native/wpas/build.sh)."
    return null
  }

  /** Starts the active profile. Returns an error message, or null when startup was begun. */
  @Synchronized
  fun start(): String? {
    autoStart.userStopped = false
    if (run != null) return "The mesh is already running."
    blocker()?.let {
      return it
    }
    val chosen = HaLowProfiles.active()!!
    // The profile's power setting is the power: nothing lowers it behind the person's back.
    val profile = chosen
    val resolved = profile.resolve()
    val password = HaLowProfiles.password(profile.id)!!
    val hw = HaLow.runningHardware()!!

    val app = App.get()
    val dir = File(app.filesDir, "wpas").also { it.mkdirs() }
    val conf = File(dir, "wpa_supplicant.conf")
    val socketName = "halow-wpas-" + randomHex(8)
    val vif = MeshVif(hw, resolved, log = HaLowLog::line, trace = BuildConfig.DEBUG)
    // what the firmware allows for this country and bandwidth, for the power list in the profile editor
    vif.onChannelPower = { dbm -> TxPowerStore.learn(profile.country, profile.opBwMhz, dbm) }
    val socket =
        try {
          LocalServerSocket(socketName)
        } catch (e: Exception) {
          return "Cannot open the bridge socket: ${e.message}"
        }
    // the batman-adv leaf node rides on the mesh interface; its soft-interface MAC is derived from
    // the chip's
    val clientMac = MeshVifTransport.clientMacFor(vif.macAddress)
    val node = BatmanNode(MeshVifTransport(vif), clientMac, log = HaLowLog::line)
    // the phone's own IPv4 host on the mesh: addressing from the profile, TAK's SA group joined
    val host = HostStack(clientMac, node::sendEthernet, log = HaLowLog::line)
    host.ipSink = { packet -> packetSink?.invoke(packet) }
    val r = Run(profile, vif, node, host, socket, conf)
    r.channelText =
        resolved.channel.let { "${it.country} ch${it.channel} · ${it.freqKhz / 1000.0} MHz · ${it.opBwMhz} MHz" }
    // IPv6 goes to the node-side stack (alfred), everything else to the IPv4 host
    node.ethernetSink = { f ->
      if (f.size >= Inet.ETH_HLEN && Inet.u16(f, 12) == Ipv6Host.ETH_IPV6) r.ipv6.onFrame(f) else host.onEthernet(f)
    }
    r.alfred.identity = { nodeRecord(r) }
    r.alfred.neighbours = { neighbourReport(r) }
    r.alfred.start()
    // an address of our own (no DHCP answer) keeps clear of what the other nodes have announced
    host.neighbours = { r.alfred.peerNodes() }
    vif.onPowerApplied = { dbm -> r.appliedTxDbm = dbm }
    // the groups the settings say to carry (TAK's by default): joined on the mesh so the nodes
    // forward them to us, and handed to the VPN for the apps (see MeshRouter.meshGroups)
    MeshRouter.meshGroups().forEach { host.joinGroup(Inet.ip(it)) }
    MeshRouter.meshGateway()?.let { host.gatewayOverride = Inet.ip(it) }
    host.listen(Cot.SA_PORT) {
      onSa(r, it)
      r.gateway?.fromMesh(it.payload)
    }
    host.listen(Cot.CHAT_PORT) { r.gateway?.fromMesh(it.payload) }
    (profile.addressing as? Addressing.Static)?.let {
      host.configureStatic(Inet.ip(it.address), it.prefixLength, it.gateway?.let(Inet::ip) ?: 0)
    }
    // Keep each lease the server grants, so that after a power cut, a battery change or a restart the phone comes back
    // with the address it had (the way the OpenMANET radios do) instead of asking from scratch and getting another.
    if (profile.addressing is Addressing.Dhcp) {
      val leaseFile = File(dir, "lease-${profile.id}.txt")
      r.leaseFile = leaseFile
      host.onLease = { l ->
        // viaGateway: this run's DHCP traffic went to the gateway (BatmanNode), so the lease is the gateway's
        val viaGateway = (node.counters["dhcp.gw.tx"]?.get() ?: 0L) > 0
        LeaseStore.save(leaseFile, l.copy(network = profile.id, viaGateway = viaGateway))
      }
    }
    vif.dataSink = { frame, _ -> r.frames.trySend(frame) }
    try {
      writePrivate(
          conf,
          WpaConfig.generate(
              resolved,
              password,
              "@$socketName",
              File(dir, "ctrl").also { it.mkdirs() }.absolutePath,
          ),
      )
    } catch (e: Exception) {
      socket.close()
      conf.delete()
      return "Cannot write the supplicant configuration: ${e.message}"
    }
    run = r
    startGateway(r)
    hw.commands?.onDataFrame = vif::onRx
    _state.value = State(Phase.STARTING, profile.name, "starting wpa_supplicant", kind = MeshLinkStatus.Kind.STARTING)
    HaLowLog.line("mesh: starting '${profile.name}' (${resolved.channel})")
    scope.launch { serveBridge(r) }
    scope.launch { launchSupplicant(r) }
    scope.launch { watch(r) }
    scope.launch { batman(r) }
    return null
  }

  /**
   * TAK's multicast groups cannot reach a TAK client on the phone through the VPN (its interface has
   * no multicast), so a loopback gateway relays them; see [TakGateway].
   */
  private fun startGateway(r: Run) {
    // Off unless asked for: TAK clients join their groups on the VPN interface, which the VPN routes
    // already serve, and a second path would deliver everything twice.
    if (!MeshRouter.prefs(App.get()).getBoolean(PREF_TAK_GATEWAY, false)) return
    val gateway =
        TakGateway(
            toMesh = { group, port, payload ->
              r.commands.trySend { r.host.sendUdp(Inet.ip(group), port, port, payload) }
            },
            log = HaLowLog::line,
        )
    val err = gateway.start()
    if (err != null) {
      HaLowLog.line("mesh: $err")
      return
    }
    r.gateway = gateway
  }

  fun stop() {
    // Every caller is a person (the Stop button, the debug command): do not start it again behind
    // their back until the dongle is replugged.
    autoStart.userStopped = true
    stopRun()
  }

  /**
   * The active profile was edited (frequency, bandwidth, power, network name, password): apply it
   * now by restarting a running mesh with the new settings. If the country changed the radio is
   * rebooted first, because its regulatory data is set at boot. A mesh that is not running is left
   * alone (it picks the new settings up when it starts), and this is never counted as the person
   * stopping the mesh, so it comes back by itself.
   */
  fun applyProfileChange() {
    if (synchronized(this) { run } == null) return
    HaLowLog.line("mesh: profile changed, restarting with the new settings")
    stopRun()
    scope.launch {
      delay(1000)
      val wanted = HaLowProfiles.active()?.country
      val booted = HaLow.bootedCountry
      if (wanted != null && booted != null && !booted.equals(wanted, ignoreCase = true)) {
        HaLow.bootNow()
        // wait for the radio to be running again (about ten seconds)
        repeat(40) {
          if (HaLow.ui.value.phase == HaLow.Phase.RUNNING && HaLow.bootedCountry == wanted.uppercase())
              return@repeat
          delay(500)
        }
      }
      // the automatic start may have brought it back already, which is just as good
      start()?.takeIf { !it.contains("already running") }?.let {
        HaLowLog.line("mesh: restart refused — $it")
      }
    }
  }

  /**
   * The dongle went away (unplugged, or the radio reset) under a running mesh. Stops the mesh
   * cleanly. This is not the person stopping it: once the radio is running again, [AutoStart]
   * starts it by itself, so unplugging and replugging the dongle just works.
   */
  fun onRadioLost() {
    if (synchronized(this) { run } == null) return
    HaLowLog.line("mesh: the radio went away, stopping the mesh")
    stopRun()
  }

  private fun stopRun() {
    val r = synchronized(this) { run } ?: return
    r.stopping = true
    HaLowLog.line("mesh: stopping")
    r.gateway?.close()
    r.process?.destroy()
    runCatching { r.socket.close() }
    runCatching { r.vif.leave() }
    HaLow.runningHardware()?.commands?.onDataFrame = null
    r.conf.delete()
    scope.launch {
      delay(1000)
      r.process?.takeIf { it.isAlive }?.destroyForcibly()
    }
    synchronized(this) { if (run === r) run = null }
    _state.value = State(Phase.STOPPED, r.profile.name)
  }

  // --- pieces
  // ---------------------------------------------------------------------------------------------

  private fun serveBridge(r: Run) {
    try {
      while (!r.stopping) {
        val sock: LocalSocket = r.socket.accept()
        // only our own uid may drive the radio, whatever name another app guesses
        if (sock.peerCredentials.uid != android.os.Process.myUid()) {
          HaLowLog.line("mesh: rejected a bridge connection from uid ${sock.peerCredentials.uid}")
          sock.close()
          continue
        }
        sock.use {
          WpasBridgeServer(r.vif, HaLowLog::line, onHello = { r.conf.delete() })
              .serve(it.inputStream, it.outputStream)
        }
        if (!r.stopping) fail(r, "the supplicant disconnected")
        return
      }
    } catch (e: Exception) {
      if (!r.stopping) fail(r, "bridge: ${e.message}")
    }
  }

  private fun launchSupplicant(r: Run) {
    val args =
        mutableListOf(binary().absolutePath, "-i", IFNAME, "-D", "halow", "-c", r.conf.absolutePath)
    args += if (BuildConfig.DEBUG) "-dd" else "-d"
    try {
      val p = ProcessBuilder(args).directory(r.conf.parentFile).redirectErrorStream(true).start()
      r.process = p
      p.inputStream.bufferedReader().useLines { lines -> lines.forEach { onSupplicantLine(r, it) } }
      val code = p.waitFor()
      if (!r.stopping) fail(r, "wpa_supplicant exited with status $code")
    } catch (e: Exception) {
      if (!r.stopping) fail(r, "cannot run wpa_supplicant: ${e.message}")
    }
  }

  /** Never let key material or the password reach the log; surface the mesh events that matter. */
  private fun onSupplicantLine(r: Run, line: String) {
    if (SECRET.containsMatchIn(line)) return
    Regex("MESH-PEER-CONNECTED (\\S+)").find(line)?.let { r.peers += it.groupValues[1] }
    Regex("MESH-PEER-DISCONNECTED (\\S+)").find(line)?.let { r.peers -= it.groupValues[1] }
    if (BuildConfig.DEBUG || NOTEWORTHY.containsMatchIn(line)) HaLowLog.line("wpas: $line")
  }

  /**
   * Feeds received frames to the batman-adv node and drives its timers once the mesh interface is
   * up (ELP, OGM, purge, repeats). All node work from the radio side happens here, never on the
   * radio's receive thread.
   */
  private suspend fun batman(r: Run) {
    // One round of the loop below is a step. A step that throws (a short USB transfer, a malformed frame) used to end the
    // whole loop without a word, leaving a mesh that looked up and did nothing until the app was restarted. A single
    // failure is logged and the loop goes on; failures that keep coming, or a loop that ends on its own, stop the mesh
    // so that it starts again by itself (fail: see AutoStart).
    var failures = 0
    try {
      while (scope.isActive && !r.stopping && run === r) {
        try {
          batmanStep(r)
          failures = 0
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          failures++
          HaLowLog.line("mesh: loop error ($failures in a row): ${e.message ?: e}")
          if (e is MorseUsbException) HaLow.onBusError(e.message ?: e.toString())
          if (failures >= 5) {
            fail(r, "the mesh loop keeps failing: ${e.message ?: e}")
            return
          }
          delay(200)
        }
      }
    } finally {
      r.frames.close()
    }
  }

  private suspend fun batmanStep(r: Run) {
    if (scope.isActive && !r.stopping && run === r) {
      // Wake for whichever comes first, so a packet from the phone's apps is not held up waiting
      // for radio frames (and the other way round); the 50 ms is only the timer tick.
      withTimeoutOrNull(50) {
        select<Unit> {
          r.frames.onReceiveCatching { res ->
            res.getOrNull()?.let { r.node.onFrame(it) }
            Unit
          }
          r.commands.onReceive { runCommand(it) }
          r.egress.onReceive {
            r.host.sendPacket(it)
            Unit
          }
        }
      }
      var f = r.frames.tryReceive().getOrNull()
      while (f != null) {
        r.node.onFrame(f)
        f = r.frames.tryReceive().getOrNull()
      }
      var c = r.commands.tryReceive().getOrNull()
      while (c != null) {
        runCommand(c)
        c = r.commands.tryReceive().getOrNull()
      }
      var p = r.egress.tryReceive().getOrNull()
      while (p != null) {
        r.host.sendPacket(p)
        p = r.egress.tryReceive().getOrNull()
      }
      if (r.vif.isRunning) {
        r.node.tick()
        // The address kept from the last run is taken up at once, before anyone has been heard (the radio is up, so
        // the confirmation request can go out); the server is asked to confirm it in the background.
        if (!r.restoreTried) {
          r.restoreTried = true
          val file = r.leaseFile
          val saved = file?.let { LeaseStore.load(it, r.profile.id) }
          if (saved != null && r.host.restoreLease(saved)) {
            r.addressingStarted = true
            r.refresh = LeaseRefresh(restoredViaGateway = saved.viaGateway)
            HaLowLog.line(
                "mesh: using the address kept from the last run (${Inet.ipString(saved.ip)}), confirming it with the server"
            )
          }
        }
        // ask for an address once there is somebody on the mesh to answer
        if (
            !r.addressingStarted &&
                r.profile.addressing is Addressing.Dhcp &&
                r.node.originatorMacs().isNotEmpty()
        ) {
          r.addressingStarted = true
          r.host.startDhcp()
        }
        r.host.tick()
        nodeTick(r)
        // A lease taken before the gateway had announced itself may be from a node with no uplink: once the gateway
        // is known, ask again through it (the old address stays in use until the answer comes).
        val viaGateway = (r.node.counters["dhcp.gw.tx"]?.get() ?: 0L) > 0
        if (
            r.refresh.shouldRediscover(
                bound = r.host.dhcpState == HostStack.DhcpState.BOUND,
                gatewayKnown = r.node.gatewayMac() != null,
                viaGateway = viaGateway,
            )
        ) {
          HaLowLog.line(
              "mesh: a gateway announced itself after the address was taken; asking for an address through it"
          )
          r.host.rediscover()
        }
      }
    }
  }

  /** Once a second: the IPv6 side and alfred (what the other nodes publish is asked for, our own is pushed if turned on). */
  private fun nodeTick(r: Run) {
    val now = System.currentTimeMillis()
    if (now - r.lastNodeTickMs < 1000) return
    r.lastNodeTickMs = now
    val publish = NodeSettings.publish
    r.alfred.publishing = publish
    r.ipv6.tick()
    // tell the neighbours who has our IPv6 address, as a Linux node does on joining; only a node that publishes needs to
    if (publish && now - r.lastAnnounceMs >= 30_000) {
      r.lastAnnounceMs = now
      r.ipv6.announce()
    }
    r.alfred.tick()
    if (now - r.lastNodeLogMs >= 60_000) {
      r.lastNodeLogMs = now
      HaLowLog.line("mesh: ${r.ipv6.describe()} ${r.alfred.describe()}")
      r.alfred.dump().forEach(HaLowLog::line)
    }
  }

  /** The name this phone goes by on the mesh: "openroute-" and the last four hex digits of its address. */
  private fun nodeName(mac: ByteArray) =
      "openroute-" + NodeAddressing.macText(mac).takeLast(5).replace(":", "")

  /** What this phone publishes about itself as a node; null until it has an address on the mesh. */
  private fun nodeRecord(r: Run): NodeRecord? {
    val ip = r.host.ip.takeIf { it != 0 }?.let(Inet::ipString) ?: return null
    val mac = NodeAddressing.macText(r.host.mac)
    return NodeRecord(
        mac = mac,
        hostname = nodeName(r.host.mac),
        ipaddr = ip,
        position = NodePosition.current(),
    )
  }

  /**
   * Who this phone hears directly, in the form the other nodes publish it, so they (and the Network tab on other phones) can
   * draw this phone's links. The speed is the rate this phone's radio uses to each; null when it hears nobody.
   */
  private fun neighbourReport(r: Run): NeighborReport? {
    val heard = r.node.snapshot().filter { it.direct && it.silentMs <= MeshTopology.LOST_AFTER_MS }
    if (heard.isEmpty()) return null
    val iface = "wlh0"
    return NeighborReport(
        mac = NodeAddressing.macText(r.host.mac),
        hostname = nodeName(r.host.mac),
        radio = heard.map { RadioNeighbor(it.mac, iface, it.silentMs, (r.vif.linkOf(it.mac)?.airKbps ?: 0).toLong()) },
        batman = heard.map { BatmanNeighbor(it.mac, iface, (r.vif.linkOf(it.mac)?.airKbps ?: 0).toLong()) },
    )
  }

  /** Publish this phone's node record to the mesh (or stop), and remember the choice. */
  fun setPublishing(on: Boolean) {
    NodeSettings.publish = on
    HaLowLog.line("mesh: publishing this phone as a node is ${if (on) "on" else "off"}")
  }

  /** The other nodes' records as the phone knows them, to the log. Returns null on success, else why not. */
  fun logNodes(): String? {
    val r = run ?: return "The mesh is not running."
    r.commands.trySend {
      HaLowLog.line("mesh: ${r.ipv6.describe()} ${r.alfred.describe()}")
      r.alfred.dump().forEach(HaLowLog::line)
    }
    return null
  }

  private fun runCommand(c: () -> Unit) {
    runCatching { c() }.onFailure { HaLowLog.line("mesh: command failed: ${it.message}") }
  }

  /** Situational awareness seen on the mesh: say so the first time each sender is heard. */
  private fun onSa(r: Run, d: HostStack.Udp) {
    val e = Cot.parse(d.payload) ?: return
    if (r.saSeen.size < 64 && r.saSeen.add(e.uid)) {
      HaLowLog.line(
          "tak: ${e.type} from ${e.callsign ?: e.uid} (${Inet.ipString(d.src)}) over the mesh"
      )
    }
  }

  /**
   * Uses [address] (blank: the router DHCP gave) as the router for traffic leaving the mesh, on the
   * running mesh; the setting itself is MeshRouter's gateway preference. Returns an error message,
   * or null.
   */
  fun setGateway(address: String): String? {
    val ip =
        if (address.isBlank()) 0
        else
            try {
              Inet.ip(address)
            } catch (e: IllegalArgumentException) {
              return "Not an IPv4 address."
            }
    val r = run ?: return null // not running: the next start reads the preference
    r.commands.trySend { r.host.gatewayOverride = ip }
    return null
  }

  /** Echo request to [address] from the phone's mesh host; the result goes to the log. */
  fun ping(address: String, size: Int = 32): String? {
    val r = run ?: return "The mesh is not running."
    val ip =
        try {
          Inet.ip(address)
        } catch (e: IllegalArgumentException) {
          return "Not an IPv4 address."
        }
    r.commands.trySend {
      r.host.ping(ip, size.coerceIn(0, 1400)) { rtt ->
        HaLowLog.line(
            "mesh: ping $address ($size B) " + (if (rtt != null) "$rtt ms" else "timed out")
        )
      }
    }
    return null
  }

  /**
   * Sends one TAK connectivity probe (a CoT "t-x-c-t" event, which clients show nothing for) to the
   * situational-awareness group, to see whether it crosses the mesh.
   */
  fun probeTak(): String? {
    val r = run ?: return "The mesh is not running."
    r.commands.trySend {
      val ok =
          r.host.sendUdp(
              Inet.ip(Cot.SA_GROUP),
              Cot.SA_PORT,
              Cot.SA_PORT,
              Cot.ping("openroute-probe-" + randomHex(4)),
          )
      HaLowLog.line("mesh: TAK probe " + if (ok) "sent" else "not sent (no address yet?)")
    }
    return null
  }

  private suspend fun watch(r: Run) {
    while (scope.isActive && !r.stopping) {
      delay(1000)
      if (r.stopping || run !== r) return
      val up = r.vif.isRunning
      val cur = _state.value
      if (cur.phase == Phase.FAILED) return
      // who is there: radios linked directly, and nodes the mesh can reach (also through others)
      val now = System.currentTimeMillis()
      val links = r.peers.size
      val nodes = r.node.originatorMacs().size
      if (up && links == 0 && nodes == 0) {
        if (r.aloneSinceMs == 0L) r.aloneSinceMs = now
      } else r.aloneSinceMs = 0L
      val address = r.host.ip.takeIf { it != 0 }?.let(Inet::ipString)
      val kind =
          MeshLinkStatus.classify(
              running = true,
              failed = false,
              joined = up,
              radioLinks = links,
              nodes = nodes,
              hasAddress = address != null,
              ownAddress = r.host.selfAssigned,
              aloneMs = if (r.aloneSinceMs == 0L) 0L else now - r.aloneSinceMs,
          )
      val topology = MeshTopology.build(r.node.snapshot(), r.alfred.peers(), r.vif::linkOf)
      _state.value =
          State(
              if (up) Phase.RUNNING else Phase.STARTING,
              r.profile.name,
              // the log and debug builds keep the radio's own words; people see `kind` (see MeshStatusText)
              if (up) "beaconing" else "waiting for the supplicant to join the mesh",
              r.vif.stats.toString() +
                  " rates[" + r.vif.rateSummary() + "] " +
                  r.node.describe() +
                  " " +
                  r.host.describe() +
                  " " +
                  r.alfred.describe() +
                  (r.gateway?.let { " " + it.describe() } ?: ""),
              r.peers.sorted(),
              address = address,
              prefixLength = r.host.prefixLength,
              selfAssigned = r.host.selfAssigned,
              nodes = nodes,
              kind = kind,
              topology = topology,
              links = MeshTopology.links(NodeAddressing.macText(r.vif.macAddress), topology, r.alfred.reports()),
              txDbm = r.appliedTxDbm?.let { Math.floor(it).toInt() },
              channelText = r.channelText,
              selfName = nodeName(r.host.mac),
              selfMac = NodeAddressing.macText(r.host.mac),
          )
    }
  }

  private fun fail(r: Run, why: String) {
    HaLowLog.line("mesh: FAILED — $why")
    r.stopping = true
    r.gateway?.close()
    runCatching { r.socket.close() }
    runCatching { r.vif.leave() }
    r.process?.destroy()
    r.conf.delete()
    HaLow.runningHardware()?.commands?.onDataFrame = null
    synchronized(this) { if (run === r) run = null }
    _state.value = State(Phase.FAILED, r.profile.name, why, kind = MeshLinkStatus.Kind.FAILED)
  }

  private fun binary() = File(App.get().applicationInfo.nativeLibraryDir, BINARY)

  /** The configuration holds the password: create it owner-only before writing a byte into it. */
  private fun writePrivate(f: File, text: String) {
    f.delete()
    val path = f.toPath()
    Files.createFile(
        path,
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
    )
    f.writeText(text)
  }

  private fun randomHex(bytes: Int) =
      ByteArray(bytes).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

  /** Lines that could expose credentials or keys. */
  private val SECRET =
      Regex(
          "password|passphrase|\\bpsk\\b|\\bpmk\\b|\\bptk\\b|\\bmtk\\b|\\bkek\\b|\\baek\\b|\\bmgtk\\b|\\bigtk\\b|sae_pwd|pwd-",
          RegexOption.IGNORE_CASE,
      )

  /** What is worth keeping in the tail log when not debugging. */
  private val NOTEWORTHY =
      Regex("MESH-|CTRL-EVENT|SAE|plink|peer|error|fail|halow:", RegexOption.IGNORE_CASE)
}
