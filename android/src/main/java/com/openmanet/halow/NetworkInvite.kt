// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.content.Intent
import com.openmanet.halow.core.profile.NetworkShare
import com.openmanet.halow.core.profile.NetworkShare.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A network link (`openroute://join?...`, what the share QR holds) that reached the app, waiting for the person to say yes.
 * Nothing is saved until [accept]: a link from outside never changes the radio settings by itself.
 */
object NetworkInvite {
  private val _pending = MutableStateFlow<Result?>(null)

  /** A [Result.Network] to confirm or a [Result.Invalid] to show; null when there is nothing to ask. */
  val pending: StateFlow<Result?> = _pending

  /** Looks at an intent that opened or reached the app; keeps it if it carries one of our links. */
  fun offer(intent: Intent?) {
    if (intent?.action != Intent.ACTION_VIEW) return
    val data = intent.data?.toString() ?: return
    val r = NetworkShare.decode(data)
    if (r !is Result.NotOurs) _pending.value = r
  }

  fun dismiss() {
    _pending.value = null
  }

  /**
   * Saves the offered network and makes it the active one, and restarts the mesh on it if the mesh is running. A network that
   * is already saved (same mesh ID, country and channel) gets the new password instead of a second copy.
   * Returns a message if it could not be saved, null on success.
   */
  fun accept(): String? {
    val offer = _pending.value as? Result.Network ?: return null
    return try {
      val existing =
          HaLowProfiles.profiles().firstOrNull {
            it.meshId == offer.profile.meshId &&
                it.country.equals(offer.profile.country, true) &&
                it.channel == offer.profile.channel &&
                it.opBwMhz == offer.profile.opBwMhz
          }
      val p = existing ?: offer.profile
      if (existing == null) HaLowProfiles.save(p)
      HaLowProfiles.setPassword(p.id, offer.password)
      HaLowProfiles.activeId = p.id
      _pending.value = null
      MeshController.applyProfileChange()
      null
    } catch (e: Exception) {
      e.message ?: "The network could not be saved."
    }
  }
}
