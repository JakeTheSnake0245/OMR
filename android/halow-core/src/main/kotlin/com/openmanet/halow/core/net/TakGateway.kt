// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Carries TAK's multicast traffic between the mesh and a TAK client on the same phone, over loopback.
 *
 * Why this exists: TAK clients send and hear situational awareness as UDP multicast, on whatever network
 * interface the phone has that supports it. Android's VPN interface does not (it is point-to-point with no
 * MULTICAST flag), and the dongle has no Android interface at all, so nothing a VPN route can do puts those groups
 * on the mesh. Plain unicast does work, so this relays instead:
 *
 *  - CoT heard on the mesh groups goes to the client as a unicast UDP datagram to 127.0.0.1:[atakPort] (ATAK's stock
 *    "0.0.0.0:4242 udp" input, which needs no setting in the client);
 *  - CoT the client sends to 127.0.0.1:[listenPort] (one output to add in the client: UDP, 127.0.0.1, that port) is
 *    multicast onto the mesh, chat to the chat group and everything else to the situational awareness group.
 *
 * Only well-formed CoT events up to [MAX_DATAGRAM] bytes are relayed either way, so another app on the phone
 * cannot use the port to put arbitrary traffic on the mesh. [toMesh] is called from the gateway's own thread.
 */
class TakGateway(
    private val toMesh: (group: String, port: Int, payload: ByteArray) -> Unit,
    private val atakPort: Int = DEFAULT_ATAK_PORT,
    private val requestedListenPort: Int = DEFAULT_LISTEN_PORT,
    private val log: (String) -> Unit = {},
    private val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
) : AutoCloseable {
    private var out: DatagramSocket? = null
    private var input: DatagramSocket? = null

    private val toClient = AtomicLong()
    private val toGroup = AtomicLong()
    private val dropped = AtomicLong()

    /** The port the client's output must point at; known once [start] has bound it. */
    @Volatile var listenPort = 0
        private set

    /** Binds the loopback port and starts relaying. Returns an error message, or null. */
    @Synchronized
    fun start(): String? {
        if (input != null) return null
        return try {
            val sock = DatagramSocket(requestedListenPort, loopback)
            input = sock
            out = DatagramSocket(0, loopback)
            listenPort = sock.localPort
            thread(name = "tak-gateway", isDaemon = true) { receiveLoop(sock) }
            log("tak: gateway on 127.0.0.1:$listenPort (to the client: 127.0.0.1:$atakPort)")
            null
        } catch (e: Exception) {
            "TAK gateway could not bind 127.0.0.1:$requestedListenPort: ${e.message}"
        }
    }

    /** CoT heard on a mesh group, for the client. */
    fun fromMesh(payload: ByteArray) {
        val o = out ?: return
        if (payload.size > MAX_DATAGRAM || Cot.parse(payload) == null) { dropped.incrementAndGet(); return }
        try {
            o.send(DatagramPacket(payload, payload.size, loopback, atakPort))
            toClient.incrementAndGet()
        } catch (e: Exception) {
            dropped.incrementAndGet()
        }
    }

    private fun receiveLoop(sock: DatagramSocket) {
        val buf = ByteArray(MAX_DATAGRAM + 1)
        while (!sock.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try {
                sock.receive(p)
            } catch (e: SocketException) {
                return
            } catch (e: Exception) {
                continue
            }
            if (p.length > MAX_DATAGRAM) { dropped.incrementAndGet(); continue }
            val data = p.data.copyOf(p.length)
            val event = Cot.parse(data)
            if (event == null) { dropped.incrementAndGet(); continue }
            val (group, port) = if (event.type.startsWith("b-t-f")) Cot.CHAT_GROUP to Cot.CHAT_PORT else Cot.SA_GROUP to Cot.SA_PORT
            toGroup.incrementAndGet()
            try {
                toMesh(group, port, data)
            } catch (e: Exception) {
                log("tak: gateway could not send to the mesh: ${e.message}")
            }
        }
    }

    fun describe(): String = "tak[toClient=${toClient.get()} toMesh=${toGroup.get()} dropped=${dropped.get()}]"

    @Synchronized
    override fun close() {
        input?.close(); out?.close()
        input = null; out = null
    }

    companion object {
        /** ATAK's default "0.0.0.0:4242 udp" input. */
        const val DEFAULT_ATAK_PORT = 4242

        /** Where the client's extra output goes: 127.0.0.1:4243 udp. */
        const val DEFAULT_LISTEN_PORT = 4243

        const val MAX_DATAGRAM = 1400
    }
}
