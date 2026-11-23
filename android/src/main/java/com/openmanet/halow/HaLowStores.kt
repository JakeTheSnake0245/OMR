// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import android.content.Context
import com.openmanet.halow.core.radio.RadioConfig
import com.tailscale.ipn.App
import org.json.JSONArray
import org.json.JSONObject

/**
 * Radio settings for the LongWave-style USB dongle. Everything except the SAE key is plain prefs;
 * the key lives only in the app's Keystore-backed encrypted prefs (like the hotspot password).
 */
object HaLowRadioStore {
  private const val PREFS = "halow_radio"
  private const val KEY_SAE = "halow_sae_key"

  private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  fun load(c: Context): RadioConfig {
    val p = prefs(c)
    val d = RadioConfig()
    return RadioConfig(
        country = p.getString("country", d.country) ?: d.country,
        channel = p.getInt("channel", d.channel),
        bandwidthMhz = p.getInt("bw", d.bandwidthMhz),
        meshId = p.getString("mesh_id", d.meshId) ?: d.meshId,
        txPowerDbm = p.getInt("txpower", d.txPowerDbm),
        meshRssiThresholdDbm = p.getInt("rssi", d.meshRssiThresholdDbm),
        beaconIntervalTu = p.getInt("beacon", d.beaconIntervalTu),
        meshForwarding = p.getBoolean("fwd", d.meshForwarding),
    )
  }

  fun save(c: Context, cfg: RadioConfig) {
    prefs(c)
        .edit()
        .putString("country", cfg.country.uppercase())
        .putInt("channel", cfg.channel)
        .putInt("bw", cfg.bandwidthMhz)
        .putString("mesh_id", cfg.meshId)
        .putInt("txpower", cfg.txPowerDbm)
        .putInt("rssi", cfg.meshRssiThresholdDbm)
        .putInt("beacon", cfg.beaconIntervalTu)
        .putBoolean("fwd", cfg.meshForwarding)
        .apply()
  }

  fun saeKey(): String = App.get().getEncryptedPrefs().getString(KEY_SAE, "") ?: ""

  fun setSaeKey(key: String) {
    App.get().getEncryptedPrefs().edit().putString(KEY_SAE, key).commit()
  }
}

/** One OpenMANET node (e.g. a Heltec HT-HD01) whose own web GUI we can open. */
data class Node(
    val id: String,
    val name: String,
    val host: String,
    val https: Boolean = false,
    val port: Int = if (https) 443 else 80,
    /** Accept this node's self-signed certificate (only ever applied to this host). */
    val allowSelfSigned: Boolean = false,
) {
  val url: String
    get() =
        "${if (https) "https" else "http"}://$host" +
            if (port == if (https) 443 else 80) "" else ":$port"

  companion object {
    private val HOST = Regex("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?")

    /**
     * Null if fine, else what is wrong. A host must be a bare name or IPv4 — no scheme, path or
     * spaces.
     */
    fun validate(name: String, host: String, port: Int): String? =
        when {
          name.isBlank() -> "Give the node a name"
          !HOST.matches(host) -> "Host must be an IP address or name, e.g. 10.41.0.1"
          port !in 1..65535 -> "Port must be 1-65535"
          else -> null
        }
  }
}

object NodeStore {
  private const val PREFS = "halow_nodes"
  private const val KEY = "nodes"

  private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  /** Seeded with the Base from the OpenMANET join card (10.41.0.1) the first time. */
  fun list(c: Context): List<Node> {
    val raw = prefs(c).getString(KEY, null) ?: return listOf(DEFAULT_BASE).also { save(c, it) }
    return try {
      val arr = JSONArray(raw)
      List(arr.length()) { i ->
        val o = arr.getJSONObject(i)
        Node(
            id = o.getString("id"),
            name = o.getString("name"),
            host = o.getString("host"),
            https = o.optBoolean("https"),
            port = o.optInt("port", 80),
            allowSelfSigned = o.optBoolean("selfSigned"),
        )
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  fun save(c: Context, nodes: List<Node>) {
    val arr = JSONArray()
    nodes.forEach {
      arr.put(
          JSONObject()
              .put("id", it.id)
              .put("name", it.name)
              .put("host", it.host)
              .put("https", it.https)
              .put("port", it.port)
              .put("selfSigned", it.allowSelfSigned)
      )
    }
    prefs(c).edit().putString(KEY, arr.toString()).apply()
  }

  fun find(c: Context, id: String): Node? = list(c).firstOrNull { it.id == id }

  private val DEFAULT_BASE = Node(id = "base", name = "Base (gateway)", host = "10.41.0.1")
}
