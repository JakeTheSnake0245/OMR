// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.openmanet.halow.core.openmanet.GeoPosition
import com.tailscale.ipn.App

/**
 * Where this phone is, for its node record on the mesh (the OpenMANET nodes publish theirs the same way, and the map of
 * nodes uses it). It only reads the last position Android already has (from whoever asked for one, ATAK for one), so it
 * costs no battery of its own, and publishes nothing unless the person turned sharing on and allowed location access.
 */
object NodePosition {
  /** A position older than this is not shared: a wrong place is worse than none. */
  private const val MAX_AGE_S = 600L

  fun hasPermission(context: Context = App.get()) =
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
          PackageManager.PERMISSION_GRANTED ||
          ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
              PackageManager.PERMISSION_GRANTED

  /** The newest recent position, or null if sharing is off, access is not allowed, or nothing recent is known. */
  fun current(): GeoPosition? {
    if (!NodeSettings.sharePosition) return null
    val context = App.get()
    if (!hasPermission(context)) return null
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    var best: Location? = null
    for (provider in
        listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )) {
      val l =
          try {
            lm.getLastKnownLocation(provider)
          } catch (_: SecurityException) {
            null // this provider needs the precise permission and only the approximate one was given
          } catch (_: Exception) {
            null
          } ?: continue
      if (best == null || l.elapsedRealtimeNanos > best.elapsedRealtimeNanos) best = l
    }
    val l = best ?: return null
    val ageS = (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000_000L
    if (ageS > MAX_AGE_S) return null
    return GeoPosition(l.latitude, l.longitude, if (l.hasAltitude()) l.altitude.toFloat() else 0f)
  }
}
