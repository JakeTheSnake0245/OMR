// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.net.Network
import com.openmanet.halow.core.net.Ipv6Host
import com.openmanet.halow.core.net.UdpTransport
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlin.concurrent.thread

/**
 * UDP over IPv6 on the phone's own Wi-Fi or Ethernet link to an OpenMANET node, for the alfred client ([UdpTransport]).
 * One socket, bound to that network (so it never goes through the VPN), listening on the alfred port and sending from it:
 * a primary answers a request to the port it came from.
 */
class SocketUdp6(private val network: Network, ifName: String, private val log: (String) -> Unit = {}) : UdpTransport, AutoCloseable {
  private val scope: NetworkInterface? = runCatching { NetworkInterface.getByName(ifName) }.getOrNull()
  @Volatile private var socket: DatagramSocket? = null
  @Volatile private var closed = false

  @Synchronized
  override fun listen(port: Int, handler: Ipv6Host.UdpHandler) {
    if (socket != null || closed) return
    val s =
        try {
          DatagramSocket(null).apply {
            network.bindSocket(this)
            reuseAddress = true
            bind(InetSocketAddress(port))
          }
        } catch (e: Exception) {
          log("alfred: cannot listen on port $port: $e")
          return
        }
    socket = s
    thread(name = "alfred-udp6", isDaemon = true) {
      val buf = ByteArray(4096)
      while (!closed) {
        try {
          val p = DatagramPacket(buf, buf.size)
          s.receive(p)
          val from = p.address as? Inet6Address ?: continue
          handler.onUdp(from.address, p.port, port, ByteArray(6), p.data.copyOfRange(p.offset, p.offset + p.length))
        } catch (e: Exception) {
          if (!closed) log("alfred: receive stopped: $e")
          break
        }
      }
    }
  }

  override fun sendUdp(dst: ByteArray, dstPort: Int, srcPort: Int, payload: ByteArray): Boolean {
    val s = socket ?: return false
    return try {
      val to = Inet6Address.getByAddress(null, dst, scope)
      s.send(DatagramPacket(payload, payload.size, to, dstPort))
      true
    } catch (e: Exception) {
      false
    }
  }

  override fun close() {
    closed = true
    runCatching { socket?.close() }
    socket = null
  }
}
