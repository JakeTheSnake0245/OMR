// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import com.tailscale.ipn.mesh.MeshRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the mesh running while the screen is off and the phone has been idle for a long time.
 *
 * A phone left alone with its screen off drops into deep sleep: the processor stops, then the system may freeze or
 * stop the app (Samsung's "sleeping apps" and battery limits do this too). The radio keeps its own clock and its
 * neighbours keep sending, but nothing on the phone answers the dongle, so the link is gone when the phone wakes.
 *
 * Two things stop that, and both are the person's choice here:
 *  - a CPU wake lock held only while the radio is up ([enabled], on by default), and
 *  - the app's exemption from battery optimisation ([isExempt] / [requestExemption]).
 *
 * The wake lock costs battery (the processor stays awake), so the switch is in Tools and the status strip keeps showing
 * the phone's charge. It is released as soon as the radio stops or the switch is turned off.
 */
object KeepAwake {
  private const val PREFS = "halow_keep_awake"
  private const val KEY = "enabled"
  private const val TAG = "OpenRoute:mesh"

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val _enabled = MutableStateFlow(true)
  private val _held = MutableStateFlow(false)
  private var lock: PowerManager.WakeLock? = null
  private var started = false

  /** The person's choice. */
  val enabled: StateFlow<Boolean> = _enabled

  /** Whether the wake lock is held right now (the radio is up and the choice is on). */
  val held: StateFlow<Boolean> = _held

  fun init(context: Context) {
    if (started) return
    started = true
    val app = context.applicationContext
    _enabled.value = runCatching { prefs(app).getBoolean(KEY, true) }.getOrDefault(true)
    scope.launch {
      combine(
              _enabled,
              HaLow.ui.map { it.phase == HaLow.Phase.RUNNING }.distinctUntilChanged(),
              // a Wi-Fi or Ethernet link to an OpenMANET node needs the phone awake just the same
              MeshRouter.status.map { it.linkUp && it.linkMode != MeshRouter.LinkMode.LONGWAVE }.distinctUntilChanged(),
          ) { on, radioUp, linkUp -> on && (radioUp || linkUp) }
          .distinctUntilChanged()
          .collect { want -> apply(app, want) }
    }
  }

  fun setEnabled(context: Context, on: Boolean) {
    runCatching { prefs(context).edit().putBoolean(KEY, on).apply() }
    _enabled.value = on
  }

  @SuppressLint("WakelockTimeout") // held for as long as the radio is up; released when it stops or the switch is turned off
  private fun apply(context: Context, want: Boolean) {
    runCatching {
      if (want) {
        if (lock == null) {
          val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
          lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG).apply { setReferenceCounted(false) }
        }
        if (lock?.isHeld != true) lock?.acquire()
        HaLowLog.line("keep awake: CPU wake lock held while the radio is up")
      } else if (lock?.isHeld == true) {
        lock?.release()
        HaLowLog.line("keep awake: CPU wake lock released")
      }
      _held.value = lock?.isHeld == true
    }
  }

  /** True when Android's battery optimisation will not put the app to sleep. */
  fun isExempt(context: Context): Boolean =
      runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(
                context.packageName
            )
          }
          .getOrDefault(false)

  /** Asks Android to exempt the app (one system dialog); falls back to the list of apps if the dialog is not available. */
  fun requestExemption(context: Context) {
    val direct =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(direct) }.isFailure) {
      runCatching {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      }
    }
  }

  /** The app's own settings page, where Samsung and others keep their extra battery limits ("Unrestricted"). */
  fun openAppSettings(context: Context) {
    runCatching {
      context.startActivity(
          Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      )
    }
  }

  private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
