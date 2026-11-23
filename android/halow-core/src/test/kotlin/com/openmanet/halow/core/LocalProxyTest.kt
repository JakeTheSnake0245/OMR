// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.web.LocalProxy
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A fake "node" (OpenWrt/LuCI stand-in) behind the proxy, driven with real sockets. */
class LocalProxyTest {
    private lateinit var upstream: HttpServer
    private lateinit var proxy: LocalProxy
    private var lastRequest: Seen? = null

    private class Seen(val method: String, val path: String, val headers: Map<String, List<String>>, val body: ByteArray)

    private fun HttpExchange.seen() = Seen(
        requestMethod, requestURI.toString(),
        requestHeaders.entries.associate { it.key.lowercase() to it.value }, requestBody.readBytes(),
    )

    @BeforeTest
    fun setUp() {
        upstream = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val up = upstream
        up.createContext("/") { ex ->
            lastRequest = ex.seen()
            val path = ex.requestURI.path
            when {
                path == "/cgi-bin/luci/" -> {
                    val b = "<html>hello</html>".toByteArray()
                    ex.responseHeaders.add("Content-Type", "text/html")
                    ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
                }
                path == "/login" -> {
                    ex.responseHeaders.add("Location", "http://127.0.0.1:${up.address.port}/cgi-bin/luci/")
                    ex.responseHeaders.add("Set-Cookie", "sysauth=abc; path=/; Secure; HttpOnly; Domain=node.local")
                    ex.sendResponseHeaders(302, -1)
                }
                path == "/echo" -> {
                    val b = lastRequest!!.body
                    ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
                }
                path == "/nocontent" -> ex.sendResponseHeaders(204, -1)
                path == "/big" -> {
                    val b = ByteArray(1_500_000) { (it % 251).toByte() }
                    ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
                }
                path == "/boom" -> {
                    val b = "nope".toByteArray()
                    ex.sendResponseHeaders(500, b.size.toLong()); ex.responseBody.use { it.write(b) }
                }
                else -> {
                    val b = "not found".toByteArray()
                    ex.sendResponseHeaders(404, b.size.toLong()); ex.responseBody.use { it.write(b) }
                }
            }
            ex.close()
        }
        up.start()
        proxy = LocalProxy(
            LocalProxy.Target("http", "127.0.0.1", up.address.port),
            { url -> url.openConnection() as HttpURLConnection },
        )
        proxy.start()
    }

    @AfterTest
    fun tearDown() {
        proxy.stop(); upstream.stop(0)
    }

    private data class Resp(val code: Int, val headers: Map<String, List<String>>, val body: ByteArray) {
        val text get() = String(body)
        fun header(n: String) = headers.entries.firstOrNull { it.key.equals(n, true) }?.value?.firstOrNull()
    }

    private fun call(path: String, method: String = "GET", cookie: String? = "omr_proxy=${proxy.token}", body: ByteArray? = null, headers: Map<String, String> = emptyMap()): Resp {
        val c = java.net.URI("http://127.0.0.1:${proxy.port}$path").toURL().openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.requestMethod = method
        cookie?.let { c.setRequestProperty("Cookie", it) }
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body) } }
        val code = c.responseCode
        val bytes = (if (code >= 400) c.errorStream else c.inputStream)?.readBytes() ?: ByteArray(0)
        return Resp(code, c.headerFields.entries.mapNotNull { (k, v) -> (k as String?)?.let { it to v } }.toMap(), bytes)
    }

    private fun raw(request: String): String =
        Socket(InetAddress.getLoopbackAddress(), proxy.port).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1)); s.getOutputStream().flush()
            String(s.getInputStream().readBytes(), Charsets.ISO_8859_1)
        }

    // --- access control ---------------------------------------------------------------------

    @Test
    fun `requests without the session cookie are refused and never reach the node`() {
        assertEquals(403, call("/cgi-bin/luci/", cookie = null).code)
        assertEquals(403, call("/cgi-bin/luci/", cookie = "omr_proxy=wrong").code)
        assertEquals(null, lastRequest)
    }

    @Test
    fun `entry token sets an HttpOnly cookie and redirects to the clean url`() {
        val r = call("/?omr=${proxy.token}", cookie = null)
        assertEquals(302, r.code)
        assertEquals("/", r.header("Location"))
        val sc = r.header("Set-Cookie")!!
        assertTrue(sc.startsWith("omr_proxy=${proxy.token}"))
        assertTrue("HttpOnly" in sc && "SameSite=Strict" in sc)
        assertEquals(null, lastRequest, "the entry request must not be forwarded")
    }

    @Test
    fun `a wrong entry token is not accepted`() {
        assertEquals(403, call("/?omr=deadbeef", cookie = null).code)
    }

    @Test
    fun `entry url keeps other query parameters`() {
        val r = call("/cgi-bin/luci/?a=1&omr=${proxy.token}&b=2", cookie = null)
        assertEquals("/cgi-bin/luci/?a=1&b=2", r.header("Location"))
    }

    @Test
    fun `absolute-form request targets cannot pick another host`() {
        val resp = raw("GET http://evil.example/steal HTTP/1.1\r\nHost: evil.example\r\nCookie: omr_proxy=${proxy.token}\r\n\r\n")
        assertTrue(resp.startsWith("HTTP/1.1 400"), resp.take(60))
        assertEquals(null, lastRequest)
    }

    // --- forwarding ---------------------------------------------------------------------------

    @Test
    fun `GET is proxied with status headers and body`() {
        val r = call("/cgi-bin/luci/")
        assertEquals(200, r.code)
        assertEquals("<html>hello</html>", r.text)
        assertEquals("text/html", r.header("Content-Type"))
        assertEquals("/cgi-bin/luci/", lastRequest!!.path)
    }

    @Test
    fun `error statuses and bodies pass through`() {
        assertEquals(404, call("/missing").code)
        val r = call("/boom")
        assertEquals(500, r.code); assertEquals("nope", r.text)
    }

    @Test
    fun `POST body and content type reach the node intact`() {
        val form = "luci_username=root&luci_password=s3cr3t%26x".toByteArray()
        val r = call("/echo", "POST", body = form, headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"))
        assertEquals(200, r.code)
        assertContentEquals(form, r.body)
        assertEquals("application/x-www-form-urlencoded", lastRequest!!.headers["content-type"]!!.first())
    }

    @Test
    fun `chunked request bodies are decoded before forwarding`() {
        val resp = raw(
            "POST /echo HTTP/1.1\r\nHost: x\r\nCookie: omr_proxy=${proxy.token}\r\nTransfer-Encoding: chunked\r\n\r\n" +
                "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n",
        )
        assertTrue(resp.startsWith("HTTP/1.1 200"), resp.take(80))
        assertTrue(resp.endsWith("hello world"))
        assertEquals("hello world", String(lastRequest!!.body))
    }

    @Test
    fun `the proxy cookie is stripped but the nodes own cookies are forwarded`() {
        call("/cgi-bin/luci/", cookie = "sysauth=abc; omr_proxy=${proxy.token}; other=1")
        val cookie = lastRequest!!.headers["cookie"]!!.joinToString(";")
        assertFalse("omr_proxy" in cookie)
        assertTrue("sysauth=abc" in cookie && "other=1" in cookie)
    }

    @Test
    fun `Host is the nodes not the loopback`() {
        call("/cgi-bin/luci/")
        assertTrue(lastRequest!!.headers["host"]!!.first().startsWith("127.0.0.1:${upstream.address.port}"))
    }

    @Test
    fun `Origin and Referer never leak the loopback address to the node`() {
        val lo = proxy.loopbackOrigin
        raw("GET /cgi-bin/luci/ HTTP/1.1\r\nHost: x\r\nCookie: omr_proxy=${proxy.token}\r\nOrigin: $lo\r\nReferer: $lo/cgi-bin/luci/\r\n\r\n")
        val node = "http://127.0.0.1:${upstream.address.port}"
        assertEquals("$node/cgi-bin/luci/", lastRequest!!.headers["referer"]!!.first())
        // The JDK's HttpURLConnection refuses to send Origin (a restricted header); Android's does send it.
        // Either way the loopback origin must not reach the node.
        lastRequest!!.headers["origin"]?.let { assertEquals(node, it.first()) }
    }

    // --- response rewriting ---------------------------------------------------------------------

    @Test
    fun `absolute Location headers are rewritten to the loopback origin`() {
        val r = call("/login")
        assertEquals(302, r.code)
        assertEquals("${proxy.loopbackOrigin}/cgi-bin/luci/", r.header("Location"))
    }

    @Test
    fun `Set-Cookie loses Secure and Domain so the cookie survives the http loopback origin`() {
        val sc = call("/login").header("Set-Cookie")!!
        assertEquals("sysauth=abc; path=/; HttpOnly", sc)
    }

    // --- edge cases -----------------------------------------------------------------------------

    @Test
    fun `204 and HEAD carry no body`() {
        assertEquals(204, call("/nocontent").code)
        val h = call("/cgi-bin/luci/", "HEAD")
        assertEquals(200, h.code); assertEquals(0, h.body.size)
    }

    @Test
    fun `a large response is relayed completely`() {
        val r = call("/big")
        assertEquals(1_500_000, r.body.size)
        assertEquals((1_499_999 % 251).toByte(), r.body.last())
    }

    @Test
    fun `an unreachable node gives 502 not a hang`() {
        val dead = LocalProxy(LocalProxy.Target("http", "127.0.0.1", 1), { url -> url.openConnection() as HttpURLConnection })
        dead.start()
        try {
            val c = java.net.URI("http://127.0.0.1:${dead.port}/").toURL().openConnection() as HttpURLConnection
            c.setRequestProperty("Cookie", "omr_proxy=${dead.token}")
            assertEquals(502, c.responseCode)
        } finally {
            dead.stop()
        }
    }

    @Test
    fun `tokens are random per instance and long enough`() {
        val other = LocalProxy(LocalProxy.Target("http", "10.41.0.1", 80), { it.openConnection() as HttpURLConnection })
        assertTrue(proxy.token.length >= 48 && proxy.token != other.token)
    }

    @Test
    fun `target origin omits default ports`() {
        assertEquals("http://10.41.0.1", LocalProxy.Target("http", "10.41.0.1", 80).origin)
        assertEquals("https://10.41.0.1", LocalProxy.Target("https", "10.41.0.1", 443).origin)
        assertEquals("http://10.41.0.1:8080", LocalProxy.Target("http", "10.41.0.1", 8080).origin)
    }
}
