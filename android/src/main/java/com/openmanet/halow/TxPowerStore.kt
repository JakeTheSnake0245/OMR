// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.content.Context
import com.tailscale.ipn.App

/**
 * The most the radio has said it will transmit for a country and bandwidth: the power the firmware applied when the
 * mesh interface's channel was set (see MeshVif.onChannelPower). The power list in the profile editor stops there
 * (TxPower.limitDbm), so it follows the real radio and its regulatory limit instead of a guess.
 */
object TxPowerStore {
  private fun prefs() = App.get().getSharedPreferences("halow_txlimit", Context.MODE_PRIVATE)

  private fun key(country: String, bwMhz: Int) = "${country.uppercase()}_$bwMhz"

  fun learn(country: String, bwMhz: Int, dbm: Double) {
    if (dbm <= 0.0 || dbm > 40.0) return
    try {
      prefs().edit().putFloat(key(country, bwMhz), dbm.toFloat()).apply()
    } catch (_: Exception) {}
  }

  /**
   * The power this phone's dongle was found able to run at (see PowerGuard): lowered by one step each time the radio
   * hung, kept for the channel width because the transmit current depends on it. Null until it has hung.
   */
  fun cap(bwMhz: Int): Int? =
      try {
        val p = prefs()
        if (p.contains("cap_$bwMhz")) p.getInt("cap_$bwMhz", 0).takeIf { it > 0 } else null
      } catch (_: Exception) {
        null
      }

  fun setCap(bwMhz: Int, dbm: Int) {
    try {
      prefs().edit().putInt("cap_$bwMhz", dbm).apply()
    } catch (_: Exception) {}
  }

  /** Clears the cap and the record of hangs behind it: the power starts from the profile's setting again. */
  fun clearCap(bwMhz: Int) {
    try {
      prefs().edit().remove("cap_$bwMhz").remove("hangs_$bwMhz").apply()
    } catch (_: Exception) {}
  }

  /** When (ms since the epoch) the radio hung at the power it is running at now, newest last (see PowerGuard.verdict). */
  fun hangs(bwMhz: Int): List<Long> =
      try {
        prefs().getString("hangs_$bwMhz", "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }
      } catch (_: Exception) {
        emptyList()
      }

  fun recordHang(bwMhz: Int, atMs: Long) {
    try {
      val kept = (hangs(bwMhz) + atMs).takeLast(8)
      prefs().edit().putString("hangs_$bwMhz", kept.joinToString(",")).apply()
    } catch (_: Exception) {}
  }

  /** Starts the record over (the power was lowered: the hangs at the old level say nothing about the new one). */
  fun clearHangs(bwMhz: Int) {
    try {
      prefs().edit().remove("hangs_$bwMhz").apply()
    } catch (_: Exception) {}
  }

  fun learned(country: String, bwMhz: Int): Double? =
      try {
        val p = prefs()
        if (p.contains(key(country, bwMhz))) p.getFloat(key(country, bwMhz), 0f).toDouble() else null
      } catch (_: Exception) {
        null
      }
}
