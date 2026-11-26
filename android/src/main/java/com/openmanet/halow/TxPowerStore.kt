// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.content.Context
import com.tailscale.ipn.App

/**
 * The most the radio has said it will transmit for a country and bandwidth: the power the firmware applied when the
 * mesh interface's channel was set (see MeshVif.onChannelPower). The power list in the profile editor stops there
 * (TxPower.limitDbm), so it follows the real radio and its regulatory limit instead of a guess.
 *
 * It only decides which levels the list offers. The power the radio transmits at is the one chosen in that list, and
 * nothing else changes it.
 */
object TxPowerStore {
  private fun prefs() = App.get().getSharedPreferences("halow_txlimit", Context.MODE_PRIVATE)

  private fun key(country: String, bwMhz: Int) = "${country.uppercase()}_$bwMhz"

  /** Earlier versions kept a lowered power and a record of hangs here and applied them over the person's setting. */
  private val leftoversRemoved by lazy {
    try {
      val p = prefs()
      val old = p.all.keys.filter { it.startsWith("cap_") || it.startsWith("hangs_") }
      if (old.isNotEmpty()) p.edit().apply { old.forEach { remove(it) } }.apply()
    } catch (_: Exception) {}
    true
  }

  fun learn(country: String, bwMhz: Int, dbm: Double) {
    if (dbm <= 0.0 || dbm > 40.0) return
    leftoversRemoved
    try {
      prefs().edit().putFloat(key(country, bwMhz), dbm.toFloat()).apply()
    } catch (_: Exception) {}
  }

  fun learned(country: String, bwMhz: Int): Double? =
      try {
        leftoversRemoved
        val p = prefs()
        if (p.contains(key(country, bwMhz))) p.getFloat(key(country, bwMhz), 0f).toDouble() else null
      } catch (_: Exception) {
        null
      }
}
