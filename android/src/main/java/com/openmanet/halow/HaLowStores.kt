// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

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
          !HOST.matches(host) -> "Host must be an IP address or a name, without http:// or a path"
          port !in 1..65535 -> "Port must be 1-65535"
          else -> null
        }
  }
}

object NodeStore {
  private const val PREFS = "halow_nodes"
  private const val KEY = "nodes"

  private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  /** Nodes are entered by the user; nothing about any particular network is pre-seeded. */
  fun list(c: Context): List<Node> {
    val raw = prefs(c).getString(KEY, null) ?: return emptyList()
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
}
