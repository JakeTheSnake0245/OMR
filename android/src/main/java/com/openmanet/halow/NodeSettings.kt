// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.content.Context
import com.tailscale.ipn.App

/** How this phone behaves as a node of an OpenMANET mesh (see core/openmanet): kept across restarts. */
object NodeSettings {
  private fun prefs() = App.get().getSharedPreferences("halow_node", Context.MODE_PRIVATE)

  /**
   * Whether the phone announces itself to the other nodes (pushes its node record to the mesh's alfred), as every
   * OpenMANET node does. On by default. Off: it still listens to the mesh's data sharing and asks for the nodes'
   * records, so it sees the others but they do not see it.
   */
  var publish: Boolean
    get() =
        try {
          prefs().getBoolean("publish", true)
        } catch (_: Exception) {
          true
        }
    set(v) {
      try {
        prefs().edit().putBoolean("publish", v).apply()
      } catch (_: Exception) {}
    }
}
