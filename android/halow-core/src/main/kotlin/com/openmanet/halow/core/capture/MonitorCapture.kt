// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.capture

import com.openmanet.halow.core.yaps.SkbChan
import com.openmanet.halow.core.yaps.SkbHeader
import com.openmanet.halow.core.yaps.Yaps
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Collects frames the chip delivers in monitor mode: counts them by kind, remembers who was heard, and
 * (optionally) writes a pcap with radiotap. Plug [onFrame] into `CommandChannel.onDataFrame`.
 */
class MonitorCapture(
    pcap: OutputStream? = null,
    private val bandwidthMhz: Int,
    private val log: (String) -> Unit = {},
) {
    class Heard(val source: String, var frames: Long, var lastRssi: Int, var ssid: String?, var meshId: String?, var lastKind: String)

    private val writer = pcap?.let { PcapWriter(it) }
    val frames = AtomicLong()
    val crcErrors = AtomicLong()
    val bytes = AtomicLong()
    private val kinds = java.util.concurrent.ConcurrentHashMap<String, AtomicLong>()
    private val heardBy = java.util.concurrent.ConcurrentHashMap<String, Heard>()
    @Volatile var firstFreqMhz = 0.0
    @Volatile var rssiMax = Int.MIN_VALUE
    @Volatile var rssiMin = Int.MAX_VALUE

    fun onFrame(queue: Int, header: SkbHeader, skb: ByteArray) {
        if (queue != Yaps.RX_Q || header.channel != SkbChan.DATA && header.channel != SkbChan.NDP_FRAMES) return
        val end = header.payloadOffset + header.len
        if (end > skb.size) return
        val rx = header.rxStatus()
        val frame = skb.copyOfRange(header.payloadOffset, end)
        frames.incrementAndGet(); bytes.addAndGet(frame.size.toLong())
        if (rx.crcError || rx.error) crcErrors.incrementAndGet()
        if (firstFreqMhz == 0.0) firstFreqMhz = rx.freqMhz
        rssiMax = maxOf(rssiMax, rx.rssi); rssiMin = minOf(rssiMin, rx.rssi)

        val sum = S1gFrames.summarize(frame)
        kinds.computeIfAbsent(sum.kind) { AtomicLong() }.incrementAndGet()
        sum.source?.let { sa ->
            val h = heardBy.computeIfAbsent(sa) { Heard(sa, 0, rx.rssi, null, null, sum.kind) }
            synchronized(h) {
                h.frames++; h.lastRssi = rx.rssi; h.lastKind = sum.kind
                sum.ssid?.let { h.ssid = it }; sum.meshId?.let { h.meshId = it }
            }
        }
        writer?.let { w ->
            synchronized(w) { w.write(rx.timestampUs.takeIf { it > 0 } ?: System.currentTimeMillis() * 1000, Radiotap.build(rx, bandwidthMhz), frame) }
        }
    }

    fun kinds(): Map<String, Long> = kinds.mapValues { it.value.get() }.toSortedMap()
    fun heard(): List<Heard> = heardBy.values.sortedByDescending { it.frames }

    fun close() {
        writer?.let { runCatching { it.flush(); it.close() } }
    }

    fun report(): String = buildString {
        append("captured ${frames.get()} frames (${bytes.get()} B, ${crcErrors.get()} with errors)")
        if (frames.get() > 0) append(" on %.1f MHz, rssi %d..%d dBm".format(firstFreqMhz, rssiMin, rssiMax))
        kinds().forEach { (k, n) -> append("\n  %-22s %d".format(k, n)) }
        heard().take(12).forEach { h ->
            append("\n  heard ${h.source}  ${h.frames} frames  rssi ${h.lastRssi}  last=${h.lastKind}")
            h.ssid?.let { append("  ssid='$it'") }; h.meshId?.let { append("  meshid='$it'") }
        }
    }
}
