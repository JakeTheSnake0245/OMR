// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import android.annotation.SuppressLint
import android.net.Network
import com.openmanet.halow.core.web.LocalProxy
import com.tailscale.ipn.mesh.MeshRouter
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Owns the single active [LocalProxy] used by the "Node web GUI" page. Upstream connections are
 * opened through the mesh [Network] (the same one MeshProbe uses), falling back to the default
 * network when no mesh link is up — e.g. the phone is on the node's own Wi-Fi.
 */
object NodeProxyHost {
  class Session(val node: Node, val proxy: LocalProxy, val viaMesh: Boolean)

  @Volatile private var current: Session? = null

  @Synchronized
  fun open(node: Node): Session {
    close()
    val net: Network? = MeshRouter.meshNetwork()
    val factory: (URL) -> HttpURLConnection = { url ->
      val conn = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
      // Only ever relax TLS for the one host the user marked, never for anything else.
      if (conn is HttpsURLConnection && node.allowSelfSigned && url.host == node.host)
          trustAnyCertificate(conn)
      conn
    }
    val target = LocalProxy.Target(if (node.https) "https" else "http", node.host, node.port)
    val proxy = LocalProxy(target, factory, { HaLowLog.line("nodegui: $it") })
    proxy.start()
    HaLowLog.line(
        "nodegui: ${node.name} ${node.url} via ${if (net != null) "mesh link" else "default network"} on ${proxy.loopbackOrigin}"
    )
    return Session(node, proxy, net != null).also { current = it }
  }

  @Synchronized
  fun close() {
    current?.proxy?.stop()
    current = null
  }

  @SuppressLint("TrustAllX509TrustManager", "CustomX509TrustManager")
  private fun trustAnyCertificate(conn: HttpsURLConnection) {
    val trustAll =
        object : X509TrustManager {
          override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

          override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit

          override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    val ctx = SSLContext.getInstance("TLS")
    ctx.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
    conn.sslSocketFactory = ctx.socketFactory
    conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
  }
}
