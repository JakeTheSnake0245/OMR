// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.web

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * A loopback-only HTTP reverse proxy that lets a WebView show ONE node's web GUI (OpenWrt LuCI on an
 * OpenMANET HT-HD01) over the mesh link.
 *
 * Why it exists: the app's own sockets are not carried by its VPN, so a WebView pointed straight at
 * 10.41.x.x would use the wrong network, and Android refuses cleartext HTTP to arbitrary hosts. The proxy
 * opens its upstream connections through [openConnection] (the platform binds those to the mesh
 * `Network`), talks cleartext only on 127.0.0.1, and may relax TLS verification for that single node.
 *
 * Safety properties (all unit-tested):
 *  - listens on the loopback interface only;
 *  - forwards ONLY to [target] — the request path is appended, a client-supplied host is never used;
 *  - every request needs a per-instance secret, delivered once via `/?omr=<token>` and kept in an
 *    HttpOnly cookie, so another app that finds the port still gets 403;
 *  - the secret cookie is stripped before forwarding to the node;
 *  - `Location`, `Origin`, `Referer` are rewritten between the loopback origin and the node's;
 *    `Secure`/`Domain` are dropped from `Set-Cookie` so cookies survive the http loopback origin.
 */
class LocalProxy(
    private val target: Target,
    private val openConnection: (URL) -> HttpURLConnection,
    private val log: (String) -> Unit = {},
    private val maxBodyBytes: Int = 64 * 1024 * 1024,
) {
    data class Target(val scheme: String, val host: String, val port: Int) {
        init {
            require(scheme == "http" || scheme == "https") { "scheme must be http or https" }
        }

        val origin: String get() = if (port == defaultPort()) "$scheme://$host" else "$scheme://$host:$port"
        private fun defaultPort() = if (scheme == "https") 443 else 80
    }

    val token: String = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "omr-proxy").also { it.isDaemon = true } }

    val port: Int get() = server?.localPort ?: -1

    /** Where to point the WebView first; sets the session cookie and redirects to `/`. */
    val entryUrl: String get() = "http://127.0.0.1:$port/?omr=$token"
    val loopbackOrigin: String get() = "http://127.0.0.1:$port"

    fun start(): Int {
        check(server == null) { "already started" }
        val s = ServerSocket(0, 32, InetAddress.getLoopbackAddress())
        server = s
        pool.execute {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: IOException) { break }
                pool.execute { handle(c) }
            }
        }
        return s.localPort
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        pool.shutdownNow()
    }

    // --- one request per connection -------------------------------------------------------------

    private class Request(
        val method: String,
        val path: String,
        val headers: List<Pair<String, String>>,
        val body: ByteArray,
    ) {
        fun header(name: String) = headers.firstOrNull { it.first.equals(name, true) }?.second
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = 30_000
                val input = s.getInputStream().buffered()
                val out = s.getOutputStream()
                val req = readRequest(input) ?: return
                respond(req, out)
            } catch (_: SocketTimeoutException) {
            } catch (e: IOException) {
                log("proxy: ${e.message}")
            } catch (e: Exception) {
                log("proxy error: $e")
            }
        }
    }

    private fun respond(req: Request, out: OutputStream) {
        // 1) the one-time entry: set the cookie, redirect to the clean URL.
        val q = req.path.substringAfter('?', "")
        val entryToken = q.split('&').firstOrNull { it.startsWith("omr=") }?.substring(4)
        if (entryToken != null && constantTimeEquals(entryToken, token)) {
            val rest = q.split('&').filter { !it.startsWith("omr=") }.joinToString("&")
            val loc = req.path.substringBefore('?').let { if (rest.isEmpty()) it else "$it?$rest" }
            writeSimple(out, 302, "Found", "", listOf("Location" to loc, "Set-Cookie" to "$COOKIE=$token; Path=/; HttpOnly; SameSite=Strict"))
            return
        }
        // 2) everything else needs the cookie.
        val cookieOk = cookies(req.header("Cookie")).any { (k, v) -> k == COOKIE && constantTimeEquals(v, token) }
        if (!cookieOk) {
            writeSimple(out, 403, "Forbidden", "Forbidden\n")
            return
        }
        if (!req.path.startsWith("/")) { // absolute-form / CONNECT etc. would let the client pick a host
            writeSimple(out, 400, "Bad Request", "Bad request\n")
            return
        }
        forward(req, out)
    }

    private fun forward(req: Request, out: OutputStream) {
        val url = URI("${target.origin}${req.path}").toURL()
        val conn = try { openConnection(url) } catch (e: Exception) {
            writeSimple(out, 502, "Bad Gateway", "Cannot reach ${target.host}: ${e.message}\n"); return
        }
        try {
            conn.requestMethod = req.method
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 6_000
            conn.readTimeout = 60_000
            for ((k, v) in req.headers) {
                val lk = k.lowercase()
                if (lk in HOP_BY_HOP || lk == "host" || lk == "content-length" || lk == "cookie") continue
                val value = when (lk) {
                    "origin", "referer" -> v.replace(loopbackOrigin, target.origin)
                    else -> v
                }
                conn.addRequestProperty(k, value)
            }
            cookies(req.header("Cookie")).filter { it.first != COOKIE }.takeIf { it.isNotEmpty() }?.let { cs ->
                conn.setRequestProperty("Cookie", cs.joinToString("; ") { "${it.first}=${it.second}" })
            }
            if (req.body.isNotEmpty() || req.method == "POST" || req.method == "PUT") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(req.body.size)
                conn.outputStream.use { it.write(req.body) }
            }

            val code = conn.responseCode
            val msg = conn.responseMessage ?: ""
            val stream: InputStream? = if (code >= 400) conn.errorStream else runCatching { conn.inputStream }.getOrNull() ?: conn.errorStream
            val noBody = req.method == "HEAD" || code == 204 || code == 304 || code in 100..199
            val body = if (noBody || stream == null) ByteArray(0) else stream.use { readLimited(it) }

            val outHeaders = ArrayList<Pair<String, String>>()
            for ((k, values) in conn.headerFields) {
                if (k == null) continue
                val lk = k.lowercase()
                if (lk in HOP_BY_HOP || lk == "content-length") continue
                for (v in values) {
                    outHeaders += k to when (lk) {
                        "location" -> v.replace(target.origin, loopbackOrigin)
                        "set-cookie" -> sanitiseSetCookie(v)
                        else -> v
                    }
                }
            }
            outHeaders += "Content-Length" to body.size.toString()
            writeResponse(out, code, msg, outHeaders, body, headOnly = req.method == "HEAD")
        } catch (e: IOException) {
            log("proxy upstream ${target.host}: ${e.message}")
            writeSimple(out, 502, "Bad Gateway", "Upstream error: ${e.message}\n")
        } finally {
            conn.disconnect()
        }
    }

    private fun readLimited(s: InputStream): ByteArray {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            bos.write(buf, 0, n)
            if (bos.size() > maxBodyBytes) throw IOException("response larger than $maxBodyBytes bytes")
        }
        return bos.toByteArray()
    }

    // --- HTTP/1.1 wire format ---------------------------------------------------------------------

    private fun readRequest(input: InputStream): Request? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 3) return null
        val headers = ArrayList<Pair<String, String>>()
        var total = line.length
        while (true) {
            val h = readLine(input) ?: return null
            if (h.isEmpty()) break
            total += h.length
            if (total > 64 * 1024) throw IOException("request headers too large")
            val i = h.indexOf(':')
            if (i > 0) headers += h.substring(0, i).trim() to h.substring(i + 1).trim()
        }
        val te = headers.firstOrNull { it.first.equals("Transfer-Encoding", true) }?.second
        val cl = headers.firstOrNull { it.first.equals("Content-Length", true) }?.second?.toIntOrNull()
        val body = when {
            te != null && te.contains("chunked", true) -> readChunked(input)
            cl != null && cl > 0 -> {
                if (cl > maxBodyBytes) throw IOException("request body too large")
                ByteArray(cl).also { readFully(input, it) }
            }
            else -> ByteArray(0)
        }
        return Request(parts[0].uppercase(), parts[1], headers, body)
    }

    private fun readChunked(input: InputStream): ByteArray {
        val bos = ByteArrayOutputStream()
        while (true) {
            val size = readLine(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: throw IOException("bad chunk size")
            if (size == 0) {
                while (readLine(input).let { it != null && it.isNotEmpty() }) { /* trailers */ }
                break
            }
            val chunk = ByteArray(size).also { readFully(input, it) }
            bos.write(chunk)
            if (bos.size() > maxBodyBytes) throw IOException("request body too large")
            readLine(input) // CRLF after chunk
        }
        return bos.toByteArray()
    }

    private fun readFully(input: InputStream, dst: ByteArray) {
        var off = 0
        while (off < dst.size) {
            val n = input.read(dst, off, dst.size - off)
            if (n < 0) throw IOException("unexpected end of request body")
            off += n
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().removeSuffix("\r")
            sb.append(b.toChar())
            if (sb.length > 16 * 1024) throw IOException("line too long")
        }
    }

    private fun writeSimple(out: OutputStream, code: Int, msg: String, body: String, extra: List<Pair<String, String>> = emptyList()) {
        val b = body.toByteArray()
        writeResponse(out, code, msg, listOf("Content-Type" to "text/plain; charset=utf-8", "Content-Length" to b.size.toString()) + extra, b, false)
    }

    private fun writeResponse(out: OutputStream, code: Int, msg: String, headers: List<Pair<String, String>>, body: ByteArray, headOnly: Boolean) {
        val sb = StringBuilder("HTTP/1.1 $code ${msg.ifEmpty { "OK" }}\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v.replace("\r", "").replace("\n", "")).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) out.write(body)
        out.flush()
    }

    // --- helpers ----------------------------------------------------------------------------------

    private fun cookies(header: String?): List<Pair<String, String>> =
        header?.split(';')?.mapNotNull { c ->
            val i = c.indexOf('=')
            if (i > 0) c.substring(0, i).trim() to c.substring(i + 1).trim() else null
        } ?: emptyList()

    /** Cookies set by an https node are `Secure`; they'd be discarded on the http loopback origin. */
    private fun sanitiseSetCookie(v: String): String =
        v.split(';').map { it.trim() }.filter { !it.equals("Secure", true) && !it.startsWith("Domain=", true) }.joinToString("; ")

    private fun constantTimeEquals(a: String, b: String) =
        MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    companion object {
        const val COOKIE = "omr_proxy"
        private val HOP_BY_HOP = setOf(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "proxy-connection",
            "te", "trailer", "transfer-encoding", "upgrade",
        )
    }
}
