// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.net.Cot
import com.openmanet.halow.core.net.TakGateway
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TakGatewayTest {
    private val lo = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun cot(type: String, uid: String = "ANDROID-1") =
        """<event version="2.0" uid="$uid" type="$type" how="h-g-i-g-o" time="t" start="t" stale="t"><point lat="1.0" lon="2.0"/><detail/></event>"""
            .toByteArray()

    private class Sent(val group: String, val port: Int, val payload: ByteArray)

    @Test
    fun `CoT from the mesh reaches the client, and CoT from the client goes to the right group`() {
        val client = DatagramSocket(0, lo).apply { soTimeout = 2000 }
        val sent = LinkedBlockingQueue<Sent>()
        TakGateway(toMesh = { g, p, d -> sent.put(Sent(g, p, d)) }, atakPort = client.localPort, requestedListenPort = 0).use { gw ->
            assertNull(gw.start())
            assertTrue(gw.listenPort > 0)

            // mesh -> client: a plain unicast datagram, byte for byte
            val sa = cot("a-f-G-U-C")
            gw.fromMesh(sa)
            val got = DatagramPacket(ByteArray(2048), 2048)
            client.receive(got)
            assertContentEquals(sa, got.data.copyOf(got.length))

            // client -> mesh: situational awareness to the SA group, chat to the chat group
            val tx = DatagramSocket(0, lo)
            fun fromClient(data: ByteArray) = tx.send(DatagramPacket(data, data.size, lo, gw.listenPort))
            fromClient(sa)
            sent.poll(2, TimeUnit.SECONDS)!!.let {
                assertEquals(Cot.SA_GROUP, it.group); assertEquals(Cot.SA_PORT, it.port); assertContentEquals(sa, it.payload)
            }
            val chat = cot("b-t-f", "GeoChat.x.y.z")
            fromClient(chat)
            sent.poll(2, TimeUnit.SECONDS)!!.let {
                assertEquals(Cot.CHAT_GROUP, it.group); assertEquals(Cot.CHAT_PORT, it.port); assertContentEquals(chat, it.payload)
            }

            // anything that is not a CoT event, or is too big for one datagram on the air, goes nowhere
            fromClient("GET / HTTP/1.0\r\n\r\n".toByteArray())
            fromClient(cot("a-f-G-U-C") + ByteArray(2000))
            gw.fromMesh("not cot".toByteArray())
            assertNull(sent.poll(400, TimeUnit.MILLISECONDS))
            client.soTimeout = 300
            assertNull(runCatching { client.receive(DatagramPacket(ByteArray(64), 64)) }.getOrNull())
            assertTrue(gw.describe().contains("toClient=1 toMesh=2 dropped=3"), gw.describe())
            tx.close()
        }
        client.close()
    }

    @Test
    fun `a port that is already taken is reported, not fatal`() {
        val taken = DatagramSocket(0, lo)
        val gw = TakGateway(toMesh = { _, _, _ -> }, requestedListenPort = taken.localPort)
        assertNotNull(gw.start())
        gw.fromMesh(cot("a-f-G-U-C")) // harmless while not running
        gw.close()
        taken.close()
    }
}
