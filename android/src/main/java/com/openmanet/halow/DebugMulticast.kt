// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import com.openmanet.halow.core.net.Cot
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/**
 * Debug-only (see HaLow's adb control): a plain app socket on a multicast group, which is what a TAK
 * client is to the phone's networks. Used to find out which interfaces an app can really join and
 * send on, and what an app hears of another app's multicast on the same phone.
 */
internal object DebugMulticast {
  private fun flags(n: NetworkInterface) =
      listOfNotNull(
              "up".takeIf { n.isUp },
              "mcast".takeIf { n.supportsMulticast() },
              "p2p".takeIf { n.isPointToPoint },
              "lo".takeIf { n.isLoopback },
          )
          .joinToString(",")

  /** Tries to join [group] on every up interface (flag or no flag) and logs what arrives for [secs]. */
  fun listen(group: String, port: Int, secs: Int) {
    thread(name = "mcast-listen") {
      try {
        val addr = InetAddress.getByName(group)
        val ifs = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        MulticastSocket(port).use { s ->
          s.reuseAddress = true
          for (nif in ifs) {
            val r =
                try {
                  s.joinGroup(InetSocketAddress(addr, port), nif)
                  "joined"
                } catch (e: Exception) {
                  "FAILED ${e.message}"
                }
            HaLowLog.line("mcast: ${nif.name} [${flags(nif)}] $r")
          }
          s.soTimeout = 500
          val end = System.currentTimeMillis() + secs * 1000L
          val buf = ByteArray(65535)
          var n = 0
          while (System.currentTimeMillis() < end) {
            val p = DatagramPacket(buf, buf.size)
            try {
              s.receive(p)
            } catch (_: SocketTimeoutException) {
              continue
            }
            n++
            val e = Cot.parse(p.data.copyOf(p.length))
            HaLowLog.line(
                "mcast: ${p.length} B from ${p.address.hostAddress}:${p.port}" +
                    (e?.let { " type=${it.type} uid=${it.uid}" } ?: "")
            )
          }
          HaLowLog.line("mcast: listener done, $n datagram(s)")
        }
      } catch (e: Exception) {
        HaLowLog.line("mcast: listener failed: $e")
      }
    }
  }

  /** Sends one TAK connectivity probe to [group], on [iface] if given, with the given TTL. */
  fun send(group: String, port: Int, iface: String?, ttl: Int) {
    thread(name = "mcast-send") {
      try {
        MulticastSocket().use { s ->
          s.timeToLive = ttl
          if (iface != null) s.networkInterface = NetworkInterface.getByName(iface)
          val data = Cot.ping("phone-mcast-test")
          s.send(DatagramPacket(data, data.size, InetAddress.getByName(group), port))
          HaLowLog.line("mcast: sent a probe to $group:$port on ${iface ?: "default"} ttl $ttl")
        }
      } catch (e: Exception) {
        HaLowLog.line("mcast: send failed: $e")
      }
    }
  }
}
