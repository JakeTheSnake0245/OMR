// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import android.net.LocalServerSocket
import android.net.LocalSocket
import com.openmanet.halow.core.batman.BatmanNode
import com.openmanet.halow.core.batman.MeshVifTransport
import com.openmanet.halow.core.mesh.MeshData
import com.openmanet.halow.core.mesh.MeshVif
import com.openmanet.halow.core.mesh.WpasBridgeServer
import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.profile.WpaConfig
import com.tailscale.ipn.App
import com.tailscale.ipn.BuildConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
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
  )

  private const val BINARY = "libwpas_halow.so"
  private const val IFNAME = "halow0"

  private val _state = MutableStateFlow(State())
  val state: StateFlow<State> = _state

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private class Run(
      val profile: MeshProfile,
      val vif: MeshVif,
      val node: BatmanNode,
      val socket: LocalServerSocket,
      val conf: File,
  ) {
    /**
     * Data frames from the radio. They arrive on the thread that holds the radio's queue lock, and
     * the batman node sends (taking that lock) while holding its own: handing frames over through
     * this queue keeps the receive thread from ever waiting on the node.
     */
    val frames = Channel<MeshData.Frame>(256, BufferOverflow.DROP_OLDEST)
    @Volatile var process: Process? = null
    @Volatile var stopping = false
    val peers = ConcurrentHashMap.newKeySet<String>()
  }

  @Volatile private var run: Run? = null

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
    if (run != null) return "The mesh is already running."
    blocker()?.let {
      return it
    }
    val profile = HaLowProfiles.active()!!
    val resolved = profile.resolve()
    val password = HaLowProfiles.password(profile.id)!!
    val hw = HaLow.runningHardware()!!

    val app = App.get()
    val dir = File(app.filesDir, "wpas").also { it.mkdirs() }
    val conf = File(dir, "wpa_supplicant.conf")
    val socketName = "halow-wpas-" + randomHex(8)
    val vif = MeshVif(hw, resolved, log = HaLowLog::line, trace = BuildConfig.DEBUG)
    val socket =
        try {
          LocalServerSocket(socketName)
        } catch (e: Exception) {
          return "Cannot open the bridge socket: ${e.message}"
        }
    // the batman-adv leaf node rides on the mesh interface; its soft-interface MAC is derived from
    // the chip's
    val node =
        BatmanNode(
            MeshVifTransport(vif),
            MeshVifTransport.clientMacFor(vif.macAddress),
            log = HaLowLog::line,
        )
    val r = Run(profile, vif, node, socket, conf)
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
    hw.commands?.onDataFrame = vif::onRx
    _state.value = State(Phase.STARTING, profile.name, "starting wpa_supplicant")
    HaLowLog.line("mesh: starting '${profile.name}' (${resolved.channel})")
    scope.launch { serveBridge(r) }
    scope.launch { launchSupplicant(r) }
    scope.launch { watch(r) }
    scope.launch { batman(r) }
    return null
  }

  fun stop() {
    val r = synchronized(this) { run } ?: return
    r.stopping = true
    HaLowLog.line("mesh: stopping")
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
    while (scope.isActive && !r.stopping && run === r) {
      var f = withTimeoutOrNull(50) { r.frames.receive() }
      while (f != null) {
        r.node.onFrame(f)
        f = r.frames.tryReceive().getOrNull()
      }
      if (r.vif.isRunning) r.node.tick()
    }
    r.frames.close()
  }

  private suspend fun watch(r: Run) {
    while (scope.isActive && !r.stopping) {
      delay(1000)
      if (r.stopping || run !== r) return
      val up = r.vif.isRunning
      val cur = _state.value
      if (cur.phase == Phase.FAILED) return
      _state.value =
          State(
              if (up) Phase.RUNNING else Phase.STARTING,
              r.profile.name,
              if (up) "beaconing" else "waiting for the supplicant to join the mesh",
              r.vif.stats.toString() + " " + r.node.describe(),
              r.peers.sorted(),
          )
    }
  }

  private fun fail(r: Run, why: String) {
    HaLowLog.line("mesh: FAILED — $why")
    r.stopping = true
    runCatching { r.socket.close() }
    runCatching { r.vif.leave() }
    r.process?.destroy()
    r.conf.delete()
    HaLow.runningHardware()?.commands?.onDataFrame = null
    synchronized(this) { if (run === r) run = null }
    _state.value = State(Phase.FAILED, r.profile.name, why)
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
