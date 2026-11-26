// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import com.openmanet.halow.core.capture.MonitorCapture
import com.openmanet.halow.core.chip.BcfImage
import com.openmanet.halow.core.chip.FirmwareImage
import com.openmanet.halow.core.chip.FirmwareNames
import com.openmanet.halow.core.chip.FirmwareVariant
import com.openmanet.halow.core.chip.HealthTracker
import com.openmanet.halow.core.chip.HostTable
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.hostif.IfType
import com.openmanet.halow.core.hostif.QosDefaults
import com.openmanet.halow.core.hostif.addInterface
import com.openmanet.halow.core.hostif.configBeaconTimer
import com.openmanet.halow.core.hostif.configBss
import com.openmanet.halow.core.hostif.meshConfig
import com.openmanet.halow.core.hostif.removeInterface
import com.openmanet.halow.core.hostif.setBssid
import com.openmanet.halow.core.hostif.setChannel
import com.openmanet.halow.core.hostif.setQosParams
import com.openmanet.halow.core.hostif.softMacStart
import com.openmanet.halow.core.net.Cot
import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.s1g.getCapabilities
import com.openmanet.halow.core.usb.MorseUsbException
import com.openmanet.halow.core.usb.RadioRecovery
import com.openmanet.halow.core.usb.UsbPermissionPolicy
import com.openmanet.halow.core.usb.UsbPermissionPolicy.Trigger
import com.openmanet.halow.core.yaps.SkbChan
import com.tailscale.ipn.BuildConfig
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Process-level owner of the USB HaLow dongle, in the same spirit as MeshRouter: initialised once
 * from [com.tailscale.ipn.App], independent of any Activity, observed by the UI through [ui] /
 * [HaLowLog.tail].
 *
 * P1 scope: detect → permission → chip ID → firmware+BCF boot → interrupt endpoint + health check.
 * It deliberately owns no VpnService: Android allows one VPN at a time and OpenMANET_Route's is the
 * one that will carry the radio's traffic (later phases feed frames into it).
 */
object HaLow {
  enum class Phase {
    NO_DEVICE,
    PERMISSION,
    PROBING,
    READY,
    BOOTING,
    RUNNING,
    FAILED,
  }

  data class FileInfo(
      val name: String,
      val sizeKiB: Long,
      val isBcf: Boolean,
      val selected: Boolean,
  )

  data class BootInfo(
      val chip: String,
      val tries: Int,
      val bootMs: Long,
      val commandAbi: String,
      val flags: String,
      val bootCode: String,
      val mac: String,
      val failsafe: Boolean,
      val bcf: String,
      val otpBoard: String,
      val maxApStations: Int?,
      /**
       * The firmware's own version string (GET_VERSION), null if the command channel isn't
       * answering.
       */
      val fwVersion: String? = null,
      val warnings: List<String>,
  )

  data class Stats(
      val upSeconds: Long = 0,
      val intEvents: Long = 0,
      val idlePolls: Long = 0,
      val intErrors: Long = 0,
      val irqRuns: Long = 0,
      val irqNonZero: Long = 0,
      val lastIrq: Int = 0,
      val healthOk: Int = 0,
      val healthFail: Int = 0,
      val halted: Boolean = false,
  )

  data class UiState(
      val phase: Phase = Phase.NO_DEVICE,
      val headline: String = "No HaLow dongle",
      val detail: String? = null,
      val usbIds: String? = null,
      val chip: String? = null,
      val files: List<FileInfo> = emptyList(),
      val firmware: String? = null,
      val bcf: String? = null,
      val autoBoot: Boolean = true,
      val country: String = "US",
      val hexTrace: Boolean = false,
      val boot: BootInfo? = null,
      val stats: Stats? = null,
  )

  enum class Kind {
    FIRMWARE,
    BCF,
  }

  private const val ACTION_PERMISSION = "com.openmanet.halow.USB_PERMISSION"
  private const val VENDOR_ID = 0x325b
  private const val PRODUCT_ID = 0x8100
  private const val HEALTH_INTERVAL_MS = 30_000L // watchdog_interval_secs default, watchdog.c:30

  /** How long a restart waits for a dongle that dropped off the USB bus to come back. */
  private const val REAPPEAR_MS = 120_000L

  // An exception that escapes a background task (the usual one: the USB layer's "device detached"
  // when the dongle is pulled mid-transfer) must not take the whole app down; the unplug itself is
  // handled by the detach receiver.
  private val scope =
      CoroutineScope(
          SupervisorJob() +
              Dispatchers.Default +
              CoroutineExceptionHandler { _, e ->
                HaLowLog.line("radio: background task stopped: ${e.message ?: e}")
              }
      )
  private val opLock = Mutex()
  private val trace = HaLowTrace()
  private val _ui = MutableStateFlow(UiState())

  /** What the HaLow page renders. */
  val ui: StateFlow<UiState> = _ui

  private var initialised = false
  private lateinit var app: Application
  private lateinit var usb: UsbManager
  private lateinit var store: FirmwareStore

  @Volatile private var session: DongleSession? = null
  private var bootedAtMs = 0L
  private var healthOk = 0
  private var healthFail = 0
  @Volatile private var halted = false
  private var monitors = emptyList<Job>()
  private val permission = UsbPermissionPolicy()

  // Recovery of a radio that stopped answering while Android still lists the dongle (see RadioRecovery).
  private val recovery = RadioRecovery()
  private var recoveryJob: Job? = null
  @Volatile private var recovering = false

  private val receiver =
      object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          when (intent.action) {
            ACTION_PERMISSION -> {
              val dev = intent.usbDevice() ?: return
              val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
              HaLowLog.line(
                  "permission ${if (granted) "GRANTED" else "DENIED"} for ${dev.deviceName}"
              )
              if (granted) {
                permission.onGranted()
                probe(dev)
              } else {
                permission.onDenied()
                setStatus(
                    Phase.PERMISSION,
                    "USB permission not granted",
                    if (permission.gaveUp) "Tap Probe, or replug the dongle, to be asked again."
                    else "You'll be asked again when you come back to the app.",
                )
              }
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
              val dev = intent.usbDevice() ?: return
              HaLowLog.line("DETACHED ${dev.deviceName}")
              permission.onDeviceGone()
              // While a restart is under way a detach is part of it (the dongle re-enumerates); otherwise it is an
              // unplug and the next plug-in starts clean.
              if (!recovering) {
                recoveryJob?.cancel()
                recovery.reset()
              }
              if (session?.device?.deviceName == dev.deviceName) {
                closeSession()
                setStatus(Phase.NO_DEVICE, "Dongle unplugged", "Plug it back in to reconnect.")
                // A mesh running on that radio cannot go on: stop it cleanly, so that it starts
                // again by itself (see AutoStart) when the dongle comes back.
                MeshController.onRadioLost()
              }
            }
          }
        }
      }

  /** Call once from Application.onCreate. */
  @Synchronized
  fun init(application: Application) {
    if (initialised) return
    initialised = true
    app = application
    usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
    store = FirmwareStore(app)
    HaLowProfiles.init(app)
    HaLowProfiles.active()?.let { store.country = it.country.uppercase() }
    trace.on = false
    val filter =
        IntentFilter().apply {
          addAction(ACTION_PERMISSION)
          addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
    ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    if (BuildConfig.DEBUG) registerDebugControl()
    publishConfig()
    HaLowLog.line(
        "HaLow: morse_driver mm8108-2.2.3 protocol; SDK ${Build.VERSION.SDK_INT}, ${Build.MODEL}"
    )
    HaLowLog.line("HaLow: firmware dir ${store.dir.absolutePath}")
    // A dongle that was already plugged in when the app started.
    findDongle()?.let { probe(it, Trigger.STARTUP) }
    watchUsb()
  }

  /** From MainActivity.onCreate/onNewIntent. Returns true if the intent was a HaLow USB event. */
  fun handleIntent(intent: Intent?): Boolean {
    if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return false
    // Not started yet (a cold start by plugging the dongle in): init() finds the dongle itself.
    if (!initialised) return false
    val dev = intent.usbDevice() ?: return false
    if (dev.vendorId != VENDOR_ID || dev.productId != PRODUCT_ID) return false
    HaLowLog.line("ATTACHED via intent: ${dev.deviceName}")
    probe(dev, Trigger.ATTACH)
    return true
  }

  /**
   * Call from MainActivity.onResume. If the dongle is plugged in but we still have no permission
   * (the dialog was lost behind the tailnet login or VPN prompt), ask again; if we have permission
   * but no session, start one. See [UsbPermissionPolicy].
   */
  fun onForeground() {
    if (!initialised) return
    val d = findDongle() ?: return
    if (usb.hasPermission(d)) {
      if (session == null && _ui.value.phase != Phase.PROBING && _ui.value.phase != Phase.BOOTING)
          probe(d, Trigger.FOREGROUND)
    } else {
      probe(d, Trigger.FOREGROUND)
    }
  }

  // --- user actions ------------------------------------------------------------------------

  fun probeNow() {
    val d = findDongle()
    if (d == null) {
      setStatus(
          Phase.NO_DEVICE,
          "No HaLow dongle",
          "Looking for USB 325b:8100 — plug the dongle in.",
      )
      return
    }
    probe(d, Trigger.USER)
  }

  fun bootNow() {
    scope.launch { boot() }
  }

  fun scanUsb() {
    val devices = usb.deviceList.values
    HaLowLog.line("--- scan: ${devices.size} USB device(s) visible to Android ---")
    if (devices.isEmpty()) HaLowLog.line("(none — check the OTG adapter/cable and host power)")
    for (d in devices) HaLowLog.lines(UsbDescriptors.report(UsbDescriptors.describe(d)))
  }

  fun setAutoBoot(on: Boolean) {
    store.autoBoot = on
    publishConfig()
  }

  fun setCountry(cc: String) {
    store.country = cc
    publishConfig()
  }

  /** The running radio, for the mesh controller; null unless the firmware is up. */
  fun runningHardware(): MorseHw? = session?.hw?.takeIf { _ui.value.phase == Phase.RUNNING }

  /** Name of the firmware image the radio booted with (null until a boot has succeeded). */
  @Volatile
  var bootedFirmwareName: String? = null
    private set

  /** The country (regulatory data) the running firmware was booted with. */
  @Volatile
  var bootedCountry: String? = null
    private set

  /**
   * Why the radio cannot be a mesh point right now, or null if it can: a mesh needs the softMAC
   * firmware (the FullMAC image supports only station and monitor).
   */
  fun meshBlocker(): String? {
    if (runningHardware() == null) return "The radio firmware is not running. Boot it first."
    val fw = bootedFirmwareName ?: return "Unknown firmware."
    val variant =
        FirmwareVariant.entries.firstOrNull { it.suffix.isNotEmpty() && fw.contains(it.suffix) }
    if (variant != null)
        return "$fw is the ${variant.name} image; a mesh needs the softMAC firmware."
    return null
  }

  fun setHexTrace(on: Boolean) {
    trace.on = on
    publishConfig()
  }

  fun select(kind: Kind, name: String) {
    if (kind == Kind.FIRMWARE) store.firmwareName = name else store.bcfName = name
    HaLowLog.line("${kind.name.lowercase()} selected: $name")
    publishConfig()
  }

  fun importFile(context: Context, uri: Uri, kind: Kind) {
    scope.launch {
      try {
        val f = withContext(Dispatchers.IO) { store.import(context.contentResolver, uri) }
        HaLowLog.line("imported ${kind.name.lowercase()}: ${f.name} (${f.length()} bytes)")
        select(kind, f.name)
      } catch (e: Exception) {
        HaLowLog.line("import failed: ${e.message}")
        _ui.update { it.copy(detail = "Import failed: ${e.message}") }
      }
    }
  }

  fun logSnapshot(): String = HaLowLog.snapshot()

  // --- debug-build remote control (adb)
  // ---------------------------------------------------------------

  private const val ACTION_DEBUG = "com.openmanet.halow.DEBUG"

  /**
   * Debug builds only (registered only when BuildConfig.DEBUG): lets a developer drive the radio
   * over adb without touching the screen, e.g.
   *
   *     adb shell am broadcast -a com.openmanet.halow.DEBUG -p <pkg> --es cmd monitor \
   *         --ei freq_khz 925000 --ei bw 2 --ei secs 30
   *
   * Senders must hold android.permission.DUMP, which the adb shell has and ordinary apps do not, so
   * another app on the phone cannot trigger boots or captures.
   */
  private fun registerDebugControl() {
    val r =
        object : BroadcastReceiver() {
          override fun onReceive(context: Context, intent: Intent) {
            val cmd = intent.getStringExtra("cmd") ?: return
            HaLowLog.line("debug: $cmd ${intent.extras?.keySet()?.joinToString()}")
            scope.launch {
              when (cmd) {
                "select" -> intent.getStringExtra("fw")?.let { select(Kind.FIRMWARE, it) }
                "boot" -> {
                  intent.getStringExtra("fw")?.let { select(Kind.FIRMWARE, it) }
                  boot()
                }
                "monitor" ->
                    runMonitor(
                        intent.getIntExtra("freq_khz", 925_000),
                        intent.getIntExtra("bw", 2),
                        intent.getIntExtra("secs", 20),
                    )
                "status" -> HaLowLog.line("debug: ${_ui.value.phase} ${_ui.value.headline}")
                // Create (or replace) a profile and make it active, without the settings screen.
                "profile_add" -> debugAddProfile(intent)
                "mesh" -> HaLowLog.line("mesh: ${MeshController.start() ?: "start requested"}")
                "mesh_stop" -> MeshController.stop()
                // Debug builds only: switch the tailnet off and on without the UI, to test that the
                // mesh VPN stands on its own (the app's CONNECT/DISCONNECT receiver needs a permission
                // that adb does not hold).
                "vpn_stop" -> com.tailscale.ipn.App.get().stopVPN()
                "vpn_start" -> com.tailscale.ipn.App.get().startVPN()
                "vif_probe" ->
                    probeVif(
                        intent.getIntExtra("type", IfType.AP),
                        meshStart = intent.getBooleanExtra("mesh_start", false),
                        mbca = intent.getIntExtra("mbca", 0),
                        beaconing = intent.getBooleanExtra("beaconing", true),
                    )
                "mesh_status" -> MeshController.state.value.let { HaLowLog.line("mesh: $it") }
                "mesh_ping" ->
                    MeshController.ping(
                            intent.getStringExtra("ip") ?: "",
                            intent.getIntExtra("size", 32),
                        )
                        ?.let { HaLowLog.line("mesh: $it") }
                // Choose how the VPN reaches the mesh (ethernet, wifi, hotspot, longwave).
                "mesh_link" ->
                    intent.getStringExtra("mode")?.let { mode ->
                      val router = com.tailscale.ipn.mesh.MeshRouter
                      router.prefs(app).edit().putString(router.KEY_LINK_MODE, mode).apply()
                      router.settingsChanged()
                      HaLowLog.line("mesh: link mode $mode")
                    }
                // The router for traffic leaving the mesh (blank: the one DHCP gave).
                "mesh_gateway" -> {
                  val ip = intent.getStringExtra("ip") ?: ""
                  val router = com.tailscale.ipn.mesh.MeshRouter
                  router.prefs(app).edit().putString(router.KEY_GATEWAY, ip).apply()
                  HaLowLog.line("mesh: gateway ${MeshController.setGateway(ip) ?: "set to ${ip.ifBlank { "DHCP's" }}"}")
                }
                // The mesh uplink: off, auto (no other network) or always.
                "mesh_uplink" ->
                    intent.getStringExtra("mode")?.let { mode ->
                      val router = com.tailscale.ipn.mesh.MeshRouter
                      router.prefs(app).edit().putString(router.KEY_UPLINK, mode).apply()
                      router.settingsChanged()
                      HaLowLog.line("mesh: uplink mode $mode")
                    }
                // What the VPN side makes of the mesh: link state, routes and packet counters.
                "mesh_net" ->
                    com.tailscale.ipn.mesh.MeshRouter.let {
                      HaLowLog.line("mesh: net ${it.status.value} ${it.counters()}")
                    }
                "mesh_probe" -> MeshController.probeTak()?.let { HaLowLog.line("mesh: $it") }
                // The phone as an OpenMANET node: announce it to the other nodes (or stop), and list the ones it knows.
                "node_publish" -> MeshController.setPublishing(intent.getBooleanExtra("on", false))
                "node_peers" -> MeshController.logNodes()?.let { HaLowLog.line("mesh: $it") }
                // A plain app socket on a multicast group, to see what apps can do on which interface.
                "mcast_listen" ->
                    DebugMulticast.listen(
                        intent.getStringExtra("group") ?: Cot.SA_GROUP,
                        intent.getIntExtra("port", Cot.SA_PORT),
                        intent.getIntExtra("secs", 20),
                    )
                "mcast_send" ->
                    DebugMulticast.send(
                        intent.getStringExtra("group") ?: Cot.SA_GROUP,
                        intent.getIntExtra("port", Cot.SA_PORT),
                        intent.getStringExtra("iface"),
                        intent.getIntExtra("ttl", 1),
                    )
              }
            }
          }
        }
    ContextCompat.registerReceiver(
        app,
        r,
        IntentFilter(ACTION_DEBUG),
        android.Manifest.permission.DUMP,
        null,
        ContextCompat.RECEIVER_EXPORTED,
    )
  }

  /**
   * Debug: bring up an interface of [type] (1 STA, 2 AP, 4 IBSS, 5 mesh) the way the mesh vif does
   * and report how the firmware answers every step, then remove it. Shows whether a refusal is
   * specific to one interface type.
   */
  private suspend fun probeVif(
      type: Int,
      meshStart: Boolean = false,
      mbca: Int = 0,
      beaconing: Boolean = true,
  ) {
    val hw = runningHardwareOrNull() ?: return HaLowLog.line("probe: radio not running")
    val cmds = hw.commands ?: return
    val mac = hw.extendedHostTable?.macAddress ?: return
    val ch = HaLowProfiles.active()?.resolve()?.channel
    withContext(Dispatchers.IO) {
      fun step(name: String, block: () -> Unit) {
        try {
          block()
          HaLowLog.line("probe[$type]: $name ok")
        } catch (e: Exception) {
          HaLowLog.line("probe[$type]: $name FAILED: ${e.message}")
        }
      }
      step("softMacStart") { cmds.softMacStart(true) }
      var vif = -1
      step("add_interface") { vif = cmds.addInterface(mac, type) }
      if (vif < 0) return@withContext
      step("get_capabilities") { cmds.getCapabilities(vif) }
      for (e in QosDefaults.MESH) step("qos aci ${e.aci}") { cmds.setQosParams(vif, e) }
      ch?.let {
        step("set_channel") {
          cmds.setChannel(it.freqKhz * 1000, it.opBwMhz, it.primBwMhz, it.prim1MhzIdx)
        }
      }
      step("bssid") { cmds.setBssid(vif, mac) }
      step("bss_config") { cmds.configBss(vif, 1000, 1, 0) }
      if (meshStart) {
        step("MESH_CONFIG start mbca=$mbca beaconing=$beaconing") {
          cmds.meshConfig(vif, true, beaconing, mbca, 25, 2048, 60_000)
        }
        Thread.sleep(3000) // let the firmware run; a stop notification shows in the log
        step("MESH_CONFIG stop") { cmds.meshConfig(vif, false, false) }
      } else {
        step("beacon_timer on") { cmds.configBeaconTimer(vif, true) }
        step("beacon_timer off") { cmds.configBeaconTimer(vif, false) }
      }
      step("remove_interface") { cmds.removeInterface(vif) }
    }
  }

  private fun runningHardwareOrNull() = runningHardware()

  /**
   * adb: `--es name N --es mesh_id ID --es country US --ei channel 46 --ei bw 2 --ei prim_bw 1 --ei
   * prim_idx 0 [--es password PW]`. Fields not given keep the profile defaults. Debug builds only.
   */
  private fun debugAddProfile(i: Intent) {
    try {
      val p =
          MeshProfile(
              id = i.getStringExtra("id") ?: java.util.UUID.randomUUID().toString(),
              name = i.getStringExtra("name") ?: "debug profile",
              meshId = i.getStringExtra("mesh_id") ?: "",
              country = i.getStringExtra("country") ?: "US",
              channel = i.getIntExtra("channel", 0),
              opBwMhz = i.getIntExtra("bw", 0),
              primBwMhz = i.getIntExtra("prim_bw", 1),
              prim1MhzIdx = i.getIntExtra("prim_idx", 0),
              txPowerDbm = if (i.hasExtra("tx")) i.getIntExtra("tx", 0) else null,
          )
      HaLowProfiles.save(p)
      i.getStringExtra("password")?.let { HaLowProfiles.setPassword(p.id, it) }
      HaLowProfiles.activeId = p.id
      HaLowLog.line("profile '${p.name}' saved and active: ${p.resolve().channel}")
    } catch (e: Exception) {
      HaLowLog.line("profile_add failed: ${e.message}")
    }
  }

  /**
   * Monitor mode (P2): add a monitor interface, tune to [freqKhz] / [bwMhz], capture whatever the
   * chip delivers for [secs] seconds into a pcap (radiotap) under files/captures/, and log a
   * summary.
   */
  suspend fun runMonitor(freqKhz: Int, bwMhz: Int, secs: Int) {
    opLock.withLock {
      val s = session
      val cmds = s?.hw?.commands
      if (s == null || cmds == null) {
        HaLowLog.line("monitor: no running radio — boot first")
        return
      }
      val mac = s.hw.extendedHostTable?.macAddress ?: byteArrayOf(2, 0, 0, 0, 0, 1)
      val dir = File(app.filesDir, "captures").also { it.mkdirs() }
      val file =
          File(dir, "monitor-${freqKhz}khz-bw$bwMhz-${System.currentTimeMillis() / 1000}.pcap")
      val cap = MonitorCapture(file.outputStream().buffered(), bwMhz) { HaLowLog.line(it) }
      val seen = ConcurrentHashMap<String, AtomicLong>()
      cmds.onDataFrame = { q, h, skb ->
        seen
            .computeIfAbsent("queue $q / ${SkbChan.name(h.channel)}") { AtomicLong() }
            .incrementAndGet()
        cap.onFrame(q, h, skb)
      }
      val events = ConcurrentHashMap<Int, AtomicLong>()
      cmds.onEvent = { id, _, _ -> events.computeIfAbsent(id) { AtomicLong() }.incrementAndGet() }
      try {
        withContext(Dispatchers.IO) {
          val vif = cmds.addInterface(mac, IfType.MON)
          HaLowLog.line("monitor: interface added, vif=$vif")
          val ch = cmds.setChannel(freqKhz * 1000, bwMhz, bwMhz, 0)
          HaLowLog.line(
              "monitor: tuned to ${freqKhz / 1000.0} MHz bw=$bwMhz, tx power ${ch.txPowerDbm} dBm; listening ${secs}s…"
          )
          kotlinx.coroutines.delay(secs * 1000L)
          runCatching { cmds.removeInterface(vif) }
        }
      } catch (e: Exception) {
        HaLowLog.line("monitor FAILED: ${e.message}")
      } finally {
        cmds.onDataFrame = null
        cmds.onEvent = null
        cap.close()
      }
      HaLowLog.line("monitor: ${cap.report()}")
      HaLowLog.line("monitor: raw packet kinds seen: ${seen.mapValues { it.value.get() }}")
      HaLowLog.line(
          "monitor: firmware events: ${events.mapValues { it.value.get() }.mapKeys { "0x%04x".format(it.key) }}"
      )
      HaLowLog.line("monitor: pcap ${file.absolutePath} (${file.length()} bytes)")
    }
  }

  /**
   * Listens on each channel of [country] at [bwMhz] in turn, [dwellMs] on each (longer than a beacon interval, 1 s), and
   * reports what was heard on every one. The radio cannot be in the mesh meanwhile: the caller stops it first. Nothing is
   * transmitted. [progress] gets (number so far, number in all, channel). Null if the radio is not running or the listening
   * failed.
   */
  suspend fun survey(
      country: String,
      bwMhz: Int,
      dwellMs: Long,
      progress: (Int, Int, Int) -> Unit,
  ): List<com.openmanet.halow.core.mesh.SurveyAnalysis.ChannelScan>? =
      opLock.withLock {
        val s = session
        val cmds = s?.hw?.commands
        if (s == null || cmds == null) return@withLock null
        val mac = s.hw.extendedHostTable?.macAddress ?: byteArrayOf(2, 0, 0, 0, 0, 1)
        val channels = com.openmanet.halow.core.s1g.S1gPlan.channels(country, bwMhz)
        val scans = ArrayList<com.openmanet.halow.core.mesh.SurveyAnalysis.ChannelScan>()
        val cap = java.util.concurrent.atomic.AtomicReference<MonitorCapture?>(null)
        cmds.onDataFrame = { q, h, skb -> cap.get()?.onFrame(q, h, skb) }
        try {
          withContext(Dispatchers.IO) {
            val vif = cmds.addInterface(mac, IfType.MON)
            try {
              channels.forEachIndexed { i, ch ->
                progress(i + 1, channels.size, ch)
                val khz = com.openmanet.halow.core.s1g.S1gPlan.classFor(country, bwMhz, ch)?.centreKhz(ch)
                if (khz == null) return@forEachIndexed
                val c = MonitorCapture(null, bwMhz)
                cap.set(c)
                val tuned = runCatching { cmds.setChannel(khz * 1000, bwMhz, bwMhz, 0) }
                if (tuned.isSuccess) kotlinx.coroutines.delay(dwellMs)
                else HaLowLog.line("survey: channel $ch refused (${tuned.exceptionOrNull()?.message})")
                cap.set(null)
                scans +=
                    com.openmanet.halow.core.mesh.SurveyAnalysis.ChannelScan(
                        ch,
                        khz / 1000.0,
                        c.heard().map { com.openmanet.halow.core.mesh.SurveyAnalysis.Heard(it.source, it.frames, it.lastRssi, it.meshId) },
                    )
              }
            } finally {
              runCatching { cmds.removeInterface(vif) }
            }
          }
          HaLowLog.line("survey: ${scans.size} channels listened to, ${scans.sumOf { it.heard.size }} sources heard")
          scans
        } catch (e: Exception) {
          HaLowLog.line("survey FAILED: ${e.message}")
          null
        } finally {
          cmds.onDataFrame = null
        }
      }

  // --- flow --------------------------------------------------------------------------------

  private fun findDongle(): UsbDevice? =
      usb.deviceList.values.firstOrNull { it.vendorId == VENDOR_ID && it.productId == PRODUCT_ID }

  private fun probe(device: UsbDevice, trigger: Trigger = Trigger.FOREGROUND) {
    if (!usb.hasPermission(device)) {
      if (!permission.shouldRequest(System.currentTimeMillis(), trigger)) {
        if (permission.gaveUp) {
          setStatus(
              Phase.PERMISSION,
              "USB permission not granted",
              "Tap Probe, or replug the dongle, to be asked again.",
          )
        }
        return
      }
      setStatus(Phase.PERMISSION, "Waiting for USB permission", "Allow access to the dongle.")
      HaLowLog.line("requesting USB permission for ${device.deviceName}")
      val pi =
          PendingIntentCompat.getBroadcast(
              app,
              0,
              Intent(ACTION_PERMISSION).setPackage(app.packageName),
              0,
              true, // the system fills in EXTRA_DEVICE / EXTRA_PERMISSION_GRANTED
          )
      usb.requestPermission(device, pi)
      return
    }
    scope.launch {
      opLock.withLock {
        closeSession()
        setStatus(Phase.PROBING, "Probing dongle…")
        val result =
            withContext(Dispatchers.IO) {
              DongleSession.open(usb, device, trace, MorseHw.Config(country = store.country)) {
                HaLowLog.line(it)
              }
            }
        when (result) {
          is DongleSession.OpenResult.Failed -> {
            result.info?.let { HaLowLog.lines(UsbDescriptors.report(it, result.rawDescriptors)) }
            HaLowLog.line("OPEN FAILED: ${result.message}")
            setStatus(Phase.FAILED, "Couldn't open the dongle", result.message)
            recovering = true // a wedged dongle can come back; try again with growing pauses (recoverLater)
          }
          is DongleSession.OpenResult.Opened -> {
            session = result.session
            HaLowLog.lines(UsbDescriptors.report(result.session.info, result.rawDescriptors))
            val ids = "${result.session.info.vidPid}  ${result.session.info.serial ?: ""}".trim()
            _ui.update { it.copy(usbIds = ids) }
            readChipAndMaybeBoot(result.session)
          }
        }
      }
      // Still not running after an attempt to bring it back: try again later (or give up, see recoverLater).
      if (recovering && _ui.value.phase != Phase.RUNNING && _ui.value.phase != Phase.PERMISSION) recoverLater()
    }
  }

  /**
   * The radio stopped answering although Android still lists the dongle (the driver decided the device
   * vanished after a run of failing transfers, the interrupt endpoint died, or the firmware halted).
   * Nothing tells us about it through a detach broadcast, so without this the mesh stayed dead until the
   * dongle was replugged. Close the dead session, stop the mesh cleanly (it starts again by itself, see
   * AutoStart), and open the dongle and boot the firmware again after a pause that grows.
   * [s] is the session the fault was seen on; if it is no longer the current one, someone got there first.
   */
  private fun radioFault(s: DongleSession?, why: String) {
    scope.launch {
      opLock.withLock {
        if (s != null && session !== s) return@withLock
        HaLowLog.line("radio: $why")
        // Decide "unplugged or not" before the reset: a reset can take the device off the bus for a moment.
        val stillListed = findDongle() != null
        if (stillListed && s != null) resetUsb(s)
        closeSession()
        MeshController.onRadioLost()
        if (!stillListed) { // really gone: the detach receiver and the next plug-in take over
          recovering = false
          setStatus(Phase.NO_DEVICE, "Dongle unplugged", "Plug it back in to reconnect.")
          return@withLock
        }
        recovering = true
        setStatus(Phase.FAILED, "The radio stopped answering", "Restarting it…")
        recoverLater()
      }
    }
  }

  /**
   * A mesh task died on a USB error. If the chip no longer answers (it reads back zeros), restart the radio now, not
   * at the second failed health check a minute or so later: the mesh is dead from the moment the transfers fail.
   * A chip that still answers is left to the health checks (the error was a one-off).
   */
  fun onBusError(why: String) {
    val s = session ?: return
    if (_ui.value.phase != Phase.RUNNING) return
    scope.launch {
      val msg =
          try {
            withContext(Dispatchers.IO) { s.hw.healthCheck() }
          } catch (_: MorseUsbException.Detached) {
            return@launch // the driver already knows: the ticker restarts the radio
          }
      if (msg != null && HealthTracker.chipGone(msg)) radioFault(s, "the chip stopped answering ($why; $msg)")
    }
  }

  /** Resets the USB device behind [s] (see DongleSession.resetBus) and gives it a moment to come back. */
  private suspend fun resetUsb(s: DongleSession) {
    val err = withContext(Dispatchers.IO) { s.resetBus() }
    HaLowLog.line(if (err == null) "radio: USB device reset" else "radio: USB reset not possible ($err)")
    if (err == null) delay(1_500)
  }

  private fun recoverLater() {
    recoveryJob?.cancel()
    val wait = recovery.nextDelayMs()
    if (wait == null) {
      recovering = false
      HaLowLog.line("radio: still not answering after ${recovery.attempts} restarts; giving up until it is replugged")
      setStatus(Phase.FAILED, "The radio will not restart", "Unplug the dongle and plug it back in.")
      return
    }
    HaLowLog.line("radio: restarting it in ${wait / 1000} s (attempt ${recovery.attempts})")
    if (recovery.patient) {
      // the quick tries are used up; nobody has to do anything, it keeps trying (a replug may still help)
      setStatus(Phase.FAILED, "The radio is not answering", "Trying again every ${wait / 60_000} minutes. Replugging the dongle may help.")
    }
    recoveryJob =
        scope.launch {
          delay(wait)
          if (_ui.value.phase == Phase.RUNNING) return@launch // another path brought it back: leave it alone
          // After a failed chip read the old session is still open: reset the USB device before trying again.
          session?.let { resetUsb(it) }
          // A dongle that glitched is often off the bus for a moment while it re-enumerates (and Android tells a
          // background app nothing when it comes back): give it a while to reappear.
          var d = findDongle()
          var waited = 0L
          while (d == null && waited < REAPPEAR_MS) {
            delay(2_000)
            waited += 2_000
            d = findDongle()
          }
          if (d == null) {
            recovering = false
            HaLowLog.line("radio: the dongle is not on the USB bus; plug it in to start the radio")
            setStatus(Phase.NO_DEVICE, "No HaLow dongle", "It dropped off the USB bus; it starts again when it is back.")
            return@launch
          }
          // A session can still be open after a failed chip read; only a running radio means it is already back.
          if (_ui.value.phase == Phase.RUNNING) return@launch
          probe(d, Trigger.RECOVERY)
        }
  }

  /**
   * Opens a dongle that is plugged in, has our USB permission and has no session: one that came back by itself after
   * dropping off the bus while the app was in the background. Android delivers a re-attach only to an activity, so
   * without this the radio stayed off until the app was opened. Cheap: one look at the USB list every few seconds.
   */
  private fun watchUsb() {
    scope.launch {
      while (isActive) {
        delay(3_000)
        if (recovering || session != null) continue // a restart is already being handled, or it is running
        // Only when we believe the dongle is absent: a restart that gave up (FAILED) waits for a replug instead of
        // being retried every few seconds.
        if (_ui.value.phase != Phase.NO_DEVICE) continue
        val d = findDongle() ?: continue
        if (usb.hasPermission(d)) {
          HaLowLog.line("radio: the dongle is back on the bus; starting the radio")
          probe(d, Trigger.RECOVERY)
        }
      }
    }
  }

  private suspend fun readChipAndMaybeBoot(s: DongleSession) {
    try {
      val id = withContext(Dispatchers.IO) { s.readChipId() }
      HaLowLog.line("chip ID @0x2d20: ${id.describe()}")
      HaLowLog.line("expected FullMAC fw : ${FirmwareNames.path(id.raw, FirmwareVariant.FULLMAC)}")
      _ui.update { it.copy(chip = "${id.hwVersion} (0x%04X)".format(id.raw)) }
      publishConfig()
      val haveFw = store.firmwareFile() != null
      setStatus(
          Phase.READY,
          "${id.hwVersion} detected",
          if (haveFw) "Ready to boot." else "Import a firmware image to boot it.",
      )
      if (store.autoBoot && haveFw) bootLocked(s)
    } catch (e: Exception) {
      HaLowLog.line("chip ID read FAILED: ${e.message}")
      setStatus(Phase.FAILED, "Chip ID read failed", e.message)
      recovering = true // the chip is not answering over USB (seen after a drop); try again later
    }
  }

  private suspend fun boot() {
    // Booting the firmware again takes the mesh interface with it. Stop the mesh cleanly first, exactly as when the
    // radio hangs: it starts again by itself once the radio is running (see AutoStart). Without this "Restart radio"
    // left a mesh that thought it was running on an interface the chip no longer had: dead until the app was restarted.
    MeshController.onRadioLost()
    opLock.withLock {
      val s = session
      if (s == null) {
        setStatus(Phase.NO_DEVICE, "No open dongle", "Plug the dongle in first.")
        return
      }
      bootLocked(s)
    }
    // "Restart radio" on a hung dongle fails the boot (the chip reads back zeros). Without this nothing tried again
    // and nothing reset the USB device: it stayed dead until the app was restarted. Same retry as after a probe.
    if (recovering && _ui.value.phase != Phase.RUNNING && _ui.value.phase != Phase.PERMISSION) recoverLater()
  }

  /**
   * morse_firmware_prepare() + the tail of morse_usb_probe(), usb.c:874-930. Caller holds [opLock].
   */
  private suspend fun bootLocked(s: DongleSession) {
    val fwFile = store.firmwareFile()
    if (fwFile == null) {
      setStatus(
          Phase.READY,
          "No radio firmware",
          if (store.hasBundled()) "The bundled firmware could not be read; reinstall the app."
          else "This build has no firmware bundled: import mm8108b2-rl.bin to continue.",
      )
      return
    }
    stopMonitors()
    s.stopInterrupts()
    halted = false
    setStatus(Phase.BOOTING, "Booting…", fwFile.name)
    val priorTrace = trace.on
    trace.on = true // capture the whole boot in hex (logcat + tail), switched off again below
    try {
      val report = withContext(Dispatchers.IO) { runBoot(s, fwFile) }
      logBootReport(report)
      s.hw.onHwStop = {
        halted = true
        HaLowLog.line("!!! FIRMWARE HALT notification from chip")
        setStatus(Phase.FAILED, "Firmware halted", "The chip raised its stop notification.")
        radioFault(s, "the firmware halted")
      }
      withContext(Dispatchers.IO) { s.hw.enableStopNotifications(true) }
      s.startInterrupts({ HaLowLog.line(it) }) { msg ->
        HaLowLog.line("INTERRUPT ENDPOINT FATAL: $msg")
        setStatus(Phase.FAILED, "Interrupt endpoint failed", msg)
        radioFault(s, "the interrupt endpoint failed: $msg")
      }
      HaLowLog.line("interrupt endpoint 0x%02X armed".format(s.endpoints.int.address))
      // First real host <-> firmware exchange over YAPS: ask the firmware for its version, then a
      // health check.
      var fwVersion: String? = null
      withContext(Dispatchers.IO) {
        try {
          s.hw.yaps?.updateStatus()
          HaLowLog.line("YAPS status: ${s.hw.yaps?.lastStatus()}")
          fwVersion = s.hw.commands?.getVersion()
          HaLowLog.line("FIRMWARE VERSION: $fwVersion")
          s.hw.commands?.healthCheck()
          HaLowLog.line("HEALTH_CHECK command: OK")
        } catch (e: Exception) {
          HaLowLog.line("host<->firmware command FAILED: ${e.message}")
        }
      }
      bootedAtMs = System.currentTimeMillis()
      healthOk = 0
      healthFail = 0
      _ui.update { it.copy(boot = bootInfo(report).copy(fwVersion = fwVersion)) }
      setStatus(
          if (report.failsafe) Phase.FAILED else Phase.RUNNING,
          if (report.failsafe) "Booted in FAILSAFE mode" else "Radio firmware running",
          "${report.chip.hwVersion} · command ABI ${report.firmwareVersion} · up in ${report.bootMs} ms",
      )
      startMonitors(s)
    } catch (_: MorseUsbException.Detached) {
      HaLowLog.line("boot aborted: device detached")
      recovering = true // if the dongle is still listed it is a fault, not an unplug (see radioFault)
    } catch (e: Exception) {
      HaLowLog.line("BOOT FAILED: ${e.message}")
      setStatus(Phase.FAILED, "Boot failed", e.message)
      recovering = true
    } finally {
      trace.on = if (_ui.value.phase == Phase.RUNNING) false else priorTrace
      publishConfig()
    }
  }

  private fun runBoot(s: DongleSession, fwFile: File): MorseHw.BootReport {
    val fw = FirmwareImage.parse(fwFile.readBytes())
    HaLowLog.line(
        "firmware ${fwFile.name}: ${fw.size} bytes, crc32 0x%08x, entry 0x%08x, "
            .format(fw.crc32, fw.entry) +
            "${fw.segments().size} load segments, BCF @0x%08x size %d"
                .format(fw.bcfAddress, fw.bcfSize)
    )
    // morse_bcf_request() with serial=="default": pick the BCF by OTP board type.
    val boardType = runCatching { s.hw.readBoardType() }.getOrNull()
    val wanted = MorseHw.bcfNameForBoardType(boardType)
    HaLowLog.line(
        "OTP board type: ${boardType?.let { "0x%04x".format(it) } ?: "unreadable"}" +
            (wanted?.let { " → upstream would load $it" } ?: "")
    )
    val bcfFile = store.bcfFor(wanted) ?: store.bcfFile()
    if (bcfFile == null)
        HaLowLog.line("WARNING: no BCF available — firmware will start in FAILSAFE mode")
    else if (wanted != null && bcfFile.name != wanted)
        HaLowLog.line("WARNING: using ${bcfFile.name}, but the OTP board type suggests $wanted")
    val bcf = bcfFile?.let { BcfImage.parse(it.readBytes()) }
    bcfFile?.let {
      HaLowLog.line("BCF ${it.name}: ${bcf?.size} bytes, crc32 0x%08x".format(bcf?.crc32 ?: 0))
    }
    bootBcfName = bcfFile?.name
    wantedBcfName = wanted
    return s.hw.boot(fw, bcf).also {
      bootedFirmwareName = fwFile.name
      bootedCountry = store.country
    }
  }

  @Volatile private var bootBcfName: String? = null

  /** The calibration file name the OTP board type asks for (the one a replacement must be saved as to be used). */
  @Volatile private var wantedBcfName: String? = null

  // --- the radio's calibration file ---------------------------------------------------------------------------------
  //
  // The board's calibration file (BCF) is what fixes the most power the radio will transmit: the dongle's has a ceiling
  // of 24.75 dBm (the same file as Morse's MF15457 module). A vendor's file made for this exact board is how that
  // ceiling is changed; software cannot raise it. The app picks the file by the board type, so a replacement is saved
  // under that name, and checked first.

  /** The calibration file the radio uses and what it allows (from the file itself). */
  class Calibration(
      val name: String,
      val sizeBytes: Int,
      /** The ceiling written in the file, dBm; null if it has none (or could not be read). */
      val maxTxDbm: Double?,
      /** Not the file bundled in the app: somebody replaced it. */
      val custom: Boolean,
  )

  /** A file the person picked, checked and not yet in use. */
  class CalibrationPreview(
      val fileName: String,
      val bytes: ByteArray,
      val maxTxDbm: Double,
      /** What it allows at 4 MHz (the rules back wider channels off), if the file says. */
      val maxTx4MhzDbm: Double?,
      val currentMaxTxDbm: Double?,
  )

  /** The calibration file in use, once the radio has been started at least once; null before that. */
  fun calibration(): Calibration? {
    if (!initialised) return null
    val name = bootBcfName ?: wantedBcfName ?: return null
    val file = store.bcfFor(name) ?: store.bcfFile() ?: return null
    val max = runCatching { BcfImage.parse(file.readBytes()).describe(store.country).maxTxDbm }.getOrNull()
    return Calibration(file.name, file.length().toInt(), max, store.isCustom(file.name))
  }

  /** Reads and checks a calibration file the person picked. Nothing is changed. */
  fun previewCalibration(context: Context, uri: Uri): Result<CalibrationPreview> =
      runCatching {
        if (!initialised) error("Not ready yet.")
        if (wantedBcfName == null) error("Start the radio once first, so the app knows which file this board needs.")
        val bytes =
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("That file cannot be opened.")
        if (bytes.size > 64 * 1024) error("That file is too large to be a calibration file.")
        val image = try { BcfImage.parse(bytes) } catch (e: Exception) { error("That is not a calibration file (${e.message}).") }
        val info = try { image.describe(store.country) } catch (e: Exception) { error("That is not a calibration file (${e.message}).") }
        val max = info.maxTxDbm ?: error("That file does not say how much power the board may use.")
        if (max < 5.0 || max > 30.0) error("That file asks for ${"%.2f".format(max)} dBm, which is not plausible; not using it.")
        // the radio must be able to take it for the current country, exactly as it would at boot
        try { image.select(store.country, false, 8192) } catch (e: Exception) { error("That file has nothing for ${store.country}: ${e.message}") }
        val name = runCatching { context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull() ?: "the file"
        CalibrationPreview(name, bytes, max, info.upperBoundFor(4), calibration()?.maxTxDbm)
      }

  /** Makes a checked file the one the radio uses from its next start. Returns an error message, or null. */
  fun applyCalibration(p: CalibrationPreview): String? {
    val name = wantedBcfName ?: return "Start the radio once first."
    return try {
      store.replace(name, p.bytes)
      HaLowLog.line("calibration: $name replaced by ${p.fileName} (${p.bytes.size} bytes, ceiling ${p.maxTxDbm} dBm); applies at the next radio start")
      publishConfig()
      null
    } catch (e: Exception) {
      "Could not save the file: ${e.message}"
    }
  }

  /** Puts the calibration file bundled in the app back. Returns an error message, or null. */
  fun restoreBundledCalibration(): String? {
    val name = wantedBcfName ?: bootBcfName ?: return "Start the radio once first."
    return if (store.restoreBundled(name)) {
      HaLowLog.line("calibration: $name restored to the bundled file; applies at the next radio start")
      publishConfig()
      null
    } else "This build has no bundled copy of $name."
  }

  private fun bootInfo(r: MorseHw.BootReport) =
      BootInfo(
          chip = "${r.chip.hwVersion} (0x%04X)".format(r.chip.raw),
          tries = r.tries,
          bootMs = r.bootMs,
          commandAbi = r.firmwareVersion.toString(),
          flags = HostTable.describeFlags(r.firmwareFlags),
          bootCode =
              r.bootCode?.let { "$it = ${HostTable.bootCodeToString(it)}" } ?: "not reported",
          mac = r.extended.macString,
          failsafe = r.failsafe,
          bcf =
              r.bcfBytesWritten?.let { "${bootBcfName ?: "BCF"} ($it bytes)" }
                  ?: "not loaded: ${r.bcfError}",
          otpBoard = r.otpBoardType?.let { "0x%04x".format(it) } ?: "unreadable",
          maxApStations = r.extended.maxApNumSta,
          warnings = r.warnings,
      )

  private fun logBootReport(r: MorseHw.BootReport) {
    HaLowLog.line(
        "=== BOOT OK in ${r.tries} ${if (r.tries == 1) "try" else "tries"}; ready after ${r.bootMs} ms ==="
    )
    HaLowLog.line(
        "chip ${r.chip.hwVersion}; OTP board=${r.otpBoardType?.let { "0x%04x".format(it) } ?: "?"} country=${r.countryUsed}"
    )
    HaLowLog.line(
        "firmware ${r.segments} segments / ${r.firmwareBytesWritten} bytes; BCF ${r.bcfBytesWritten ?: "NOT loaded (${r.bcfError})"}"
    )
    HaLowLog.line(
        "command ABI ${r.firmwareVersion} (port targets 57.20.0); flags ${HostTable.describeFlags(r.firmwareFlags)}"
    )
    HaLowLog.line(
        "boot code ${r.bootCode?.let { "$it = ${HostTable.bootCodeToString(it)}" } ?: "n/a"}; MAC ${r.extended.macString}"
    )
    r.warnings.forEach { HaLowLog.line("WARNING: $it") }
  }

  // --- monitors ------------------------------------------------------------------------------

  private fun startMonitors(s: DongleSession) {
    stopMonitors()
    val ticker = scope.launch {
      var ticks = 0
      while (isActive) {
        delay(1000)
        ticks++
        // The driver decided the device vanished (a run of failing transfers) but Android never said so.
        if (!s.bus.isAttached) {
          radioFault(s, "the radio stopped answering over USB")
          return@launch
        }
        // A restarted radio that has stayed up this long is healthy: the next fault starts the waits over.
        if (recovering && recovery.isStable(ticks * 1000L)) {
          recovering = false
          recovery.reset()
          HaLowLog.line("radio: restarted and stable")
        }
        val st = stats(s)
        _ui.update { it.copy(stats = st) }
        if (ticks % 60 == 0) HaLowLog.line("stability: ${st.summary()}")
      }
    }
    val health = scope.launch {
      val verdict = HealthTracker()
      while (isActive) {
        delay(HEALTH_INTERVAL_MS)
        val msg =
            try {
              withContext(Dispatchers.IO) { s.hw.healthCheck() }
            } catch (_: MorseUsbException.Detached) {
              return@launch
            }
        if (msg == null) healthOk++
        else {
          healthFail++
          HaLowLog.line("HEALTH CHECK FAILED: $msg")
        }
        // A dongle can hang while its USB bridge still answers (every read comes back zero), so the driver never
        // decides it has gone: restart the radio the same way as for a dead one (USB reset, firmware, mesh).
        if (verdict.record(msg)) {
          radioFault(s, "the radio failed its health check ${verdict.failuresInARow} times in a row ($msg)")
          return@launch
        }
      }
    }
    monitors = listOf(ticker, health)
  }

  private fun stopMonitors() {
    monitors.forEach { it.cancel() }
    monitors = emptyList()
  }

  private fun stats(s: DongleSession): Stats {
    val i = s.interrupts?.stats
    val irq = s.hw.irqStats
    return Stats(
        upSeconds = if (bootedAtMs == 0L) 0 else (System.currentTimeMillis() - bootedAtMs) / 1000,
        intEvents = i?.completions?.get() ?: 0,
        idlePolls = i?.idlePolls?.get() ?: 0,
        intErrors = i?.errors?.get() ?: 0,
        irqRuns = i?.irqRuns?.get() ?: 0,
        irqNonZero = irq.nonZero,
        lastIrq = irq.lastStatus,
        healthOk = healthOk,
        healthFail = healthFail,
        halted = halted,
    )
  }

  private fun Stats.summary() =
      "up %02d:%02d:%02d | int evt=%d idle=%d err=%d | irq runs=%d nz=%d last=0x%x | health ok=%d fail=%d%s"
          .format(
              upSeconds / 3600,
              upSeconds / 60 % 60,
              upSeconds % 60,
              intEvents,
              idlePolls,
              intErrors,
              irqRuns,
              irqNonZero,
              lastIrq,
              healthOk,
              healthFail,
              if (halted) " | HALTED" else "",
          )

  private fun closeSession() {
    stopMonitors()
    session?.close()
    session = null
    bootedAtMs = 0
    _ui.update { it.copy(chip = null, boot = null, stats = null, usbIds = null) }
  }

  // --- state helpers ----------------------------------------------------------------------------

  private fun setStatus(phase: Phase, headline: String, detail: String? = null) {
    _ui.update { it.copy(phase = phase, headline = headline, detail = detail) }
  }

  private fun publishConfig() {
    val fw = store.firmwareFile()
    val bcf = store.bcfFile()
    _ui.update {
      it.copy(
          files =
              store.files().map { f ->
                FileInfo(
                    f.name,
                    f.length() / 1024,
                    f.name.startsWith("bcf"),
                    f.name == fw?.name || f.name == bcf?.name,
                )
              },
          firmware = fw?.name,
          bcf = bcf?.name,
          autoBoot = store.autoBoot,
          country = store.country,
          hexTrace = trace.on,
      )
    }
  }

  private fun Intent.usbDevice(): UsbDevice? =
      if (Build.VERSION.SDK_INT >= 33)
          getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
      else @Suppress("DEPRECATION") getParcelableExtra(UsbManager.EXTRA_DEVICE)
}
