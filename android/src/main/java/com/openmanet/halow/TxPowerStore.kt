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

  fun learned(country: String, bwMhz: Int): Double? =
      try {
        val p = prefs()
        if (p.contains(key(country, bwMhz))) p.getFloat(key(country, bwMhz), 0f).toDouble() else null
      } catch (_: Exception) {
        null
      }
}
