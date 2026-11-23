// SPDX-License-Identifier: GPL-2.0-or-later
//
// The chip interface for the MM81xx: packets to/from the chip over the YAPS windows.
// Port of yaps_hw.c (write_pkts, read_pkts, update_status — :250-560, :560-660) and the work loop,
// rx dispatch and tx queues of yaps.c (:85-126, :173-300, :451-600) — morse_driver tag mm8108-2.2.3.
package com.openmanet.halow.core.yaps

import com.openmanet.halow.core.chip.Clock
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.getLe32
import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.putLe32
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A packet received from the chip: which from-chip queue it came on, and the whole skb (header first). */
class FromChip(val queue: Int, val skb: ByteArray)

/** Receives what the engine pulls out of the chip. */
interface YapsSink {
    /** A command response or event (queue CMD_RESP, skb header already stripped). */
    fun onCommandPacket(payload: ByteArray)

    /** A received data/management frame, TX status, etc. — [skb] is the whole skb including its header. */
    fun onData(queue: Int, header: SkbHeader, skb: ByteArray)
}

class YapsEngine(
    private val hw: MorseHw,
    val table: YapsTable,
    /** Extended-host-table tag 2: the firmware stamps an XOR checksum into every skb header it sends. */
    private val validateChecksum: Boolean,
    private val clock: Clock,
    private val log: (String) -> Unit = {},
) {
    class Stats {
        @Volatile var rxPkts = 0L
        @Volatile var rxBytes = 0L
        @Volatile var rxCmd = 0L
        @Volatile var rxBadSync = 0L
        @Volatile var rxBadChecksum = 0L
        @Volatile var rxBadDelimiter = 0L
        @Volatile var txPkts = 0L
        @Volatile var txBytes = 0L
        @Volatile var txNoRoom = 0L
        @Volatile var services = 0L
    }

    val stats = Stats()
    var sink: YapsSink? = null

    private val lock = ReentrantLock()
    private var status: YapsStatus = YapsStatus.EMPTY
    private val txQueues = Array(Yaps.NUM_TC_Q) { ConcurrentLinkedQueue<ByteArray>() }

    /** The most recent status registers (for diagnostics). */
    fun lastStatus(): YapsStatus = status

    /** morse_yaps_hw_read_table(): enable the two YAPS interrupts. */
    fun start() {
        hw.irqEnable(Yaps.IRQ_FC_PKT_WAITING, true)
        hw.irqEnable(Yaps.IRQ_FC_PACKET_FREED_UP, true)
    }

    fun stop() {
        runCatching {
            hw.irqEnable(Yaps.IRQ_FC_PKT_WAITING, false)
            hw.irqEnable(Yaps.IRQ_FC_PACKET_FREED_UP, false)
        }
    }

    /** Queue a packet (a complete skb: header + payload) for transmission on [tcQueue]. */
    fun enqueue(tcQueue: Int, skb: ByteArray) {
        require(tcQueue in 0 until Yaps.NUM_TC_Q) { "bad tc queue $tcQueue" }
        txQueues[tcQueue].add(skb)
    }

    /** yaps_irq_handler(), yaps.c:85-100 — the chip has something for us (or freed some room). */
    fun onIrq(irqStatus: Int) {
        if (irqStatus and ((1 shl Yaps.IRQ_FC_PKT_WAITING) or (1 shl Yaps.IRQ_FC_PACKET_FREED_UP)) != 0) service()
    }

    /**
     * morse_yaps_work(), yaps.c:518-600, minus power save: refresh the status registers, drain the
     * chip→host stream, then push whatever is queued host→chip (commands first, then beacons, mgmt, data).
     * Returns true if more work remains (stream larger than one window, or packets that did not fit).
     */
    fun service(): Boolean = lock.withLock {
        stats.services++
        updateStatus()
        var more = false
        if (status.fcRxBytesInQueue > 0) {
            val (pkts, again) = readPkts()
            for (p in pkts) dispatch(p)
            more = again
        }
        for (q in intArrayOf(Yaps.CMD_Q, Yaps.BEACON_Q, Yaps.MGMT_Q, Yaps.TX_Q)) {
            if (txQueues[q].isNotEmpty() && !sendQueued(q)) more = true
        }
        more
    }

    // --- status registers (yaps_hw.c:560-640) ---------------------------------------------------------

    /** morse_yaps_hw_update_status(): read the 72-byte block, retrying while the chip holds its lock word. */
    fun updateStatus() {
        val deadline = clock.nowMs() + STATUS_READ_TIMEOUT_MS
        var s: YapsStatus
        while (true) {
            if (clock.nowMs() > deadline) throw YapsException("timed out reading status registers")
            s = YapsStatus.parse(hw.dmRead(table.statusRegsAddr, YapsStatus.SIZE))
            if (s.lock == 0) break
            clock.sleepMs(1)
        }
        status = s
        // Host and chip desynchronised (chip crashed mid-transaction): "We cannot recover from this."
        if (s.tcDelimCrcFail != 0) throw YapsException("chip reported a to-chip delimiter CRC failure — YAPS desynchronised")
    }

    // --- host → chip -----------------------------------------------------------------------------------

    /** morse_yaps_will_fit(), yaps_hw.c:241-283 (decrements the local copy of the counters when it fits). */
    private class Budget(val pages: IntArray, val pkts: IntArray)

    private fun budget(): Budget = Budget(
        IntArray(Yaps.NUM_TC_Q) { status.poolPages(it) },
        IntArray(Yaps.NUM_TC_Q) { status.queuedPkts(it) },
    )

    private fun qSize(q: Int) = when (q) {
        Yaps.TX_Q -> table.tcTxQSize; Yaps.CMD_Q -> table.tcCmdQSize; Yaps.BEACON_Q -> table.tcBeaconQSize; else -> table.tcMgmtQSize
    }

    private fun fits(b: Budget, q: Int, len: Int, take: Boolean): Boolean {
        val pages = Yaps.pagesRequired(len, table.reservedPageSize)
        val ok = pages <= b.pages[q] && qSize(q) - b.pkts[q] > 0
        if (ok && take) { b.pages[q] -= pages; b.pkts[q] += 1 }
        return ok
    }

    private fun sendQueued(q: Int): Boolean {
        val batch = ArrayList<ByteArray>()
        val peek = txQueues[q].iterator()
        while (peek.hasNext() && batch.size < MAX_PKTS_PER_TX_TXN) batch += peek.next()
        val sent = writePkts(q, batch)
        repeat(sent) { txQueues[q].poll() }
        return sent == batch.size && txQueues[q].isEmpty()
    }

    /**
     * morse_yaps_hw_write_pkts(), yaps_hw.c:285-352. Packs `[delimiter][data padded to a word]` for as many
     * packets as fit the chip's pools/queues, in windows of at most [Yaps.WINDOW_BYTES] (never splitting a
     * packet), sets the IRQ bit on the last packet written, and writes the stream to the YDS window.
     * Returns how many packets were sent (0 if the first did not fit).
     */
    fun writePkts(tcQueue: Int, pkts: List<ByteArray>): Int = lock.withLock {
        val b = budget()
        // yaps_hw.c:275: err-check of pkts[0]: too big / not fitting
        var sent = 0
        var pendingInBatch = 0
        val buf = ByteArrayOutputStream()
        for ((i, p) in pkts.withIndex()) {
            if (p.size + table.reservedPageSize > Yaps.MAX_PKT_BYTES) throw YapsException("packet of ${p.size} bytes exceeds YAPS max")
            if (!fits(b, tcQueue, p.size, take = true)) {
                stats.txNoRoom++
                break
            }
            val padded = p.size + Yaps.calcPadding(p.size)
            val tx = padded + 4
            if (buf.size() + tx > Yaps.WINDOW_BYTES) {
                flushWindow(buf); sent += pendingInBatch; pendingInBatch = 0
            }
            // IRQ on the last packet we will send (the next one is missing or does not fit)
            val next = pkts.getOrNull(i + 1)
            val last = next == null || !fits(Budget(b.pages.copyOf(), b.pkts.copyOf()), tcQueue, next.size, take = false)
            val delim = Yaps.delimiter(table.reservedPageSize, padded, tcQueue, last)
            val word = ByteArray(4); putLe32(word, 0, delim)
            buf.write(word)
            buf.write(p)
            repeat(padded - p.size) { buf.write(0) }
            pendingInBatch++
            stats.txPkts++; stats.txBytes += p.size
        }
        if (buf.size() > 0) { flushWindow(buf); sent += pendingInBatch }
        sent
    }

    private fun flushWindow(buf: ByteArrayOutputStream) {
        hw.dmWrite(table.ydsAddr, buf.toByteArray())
        buf.reset()
    }

    // --- chip → host -----------------------------------------------------------------------------------

    /**
     * morse_yaps_hw_read_pkts(), yaps_hw.c:379-483: read the pending stream (one window at a time), split
     * `[delimiter][data][padding]` into packets. An invalid delimiter ends the batch; the second value is
     * true when more than one window was pending ("again").
     */
    fun readPkts(maxPkts: Int = MAX_PKTS_PER_RX): Pair<List<FromChip>, Boolean> = lock.withLock {
        var remaining = status.fcRxBytesInQueue
        val out = ArrayList<FromChip>()
        if (maxPkts == 0 || remaining == 0) return@withLock out to false
        if (remaining < 0) throw YapsException("negative byte count in status registers")
        var again = false
        if (remaining > Yaps.WINDOW_BYTES) { remaining = Yaps.WINDOW_BYTES; again = true }

        var buf = hw.dmRead(table.yslAddr, remaining)
        var p = 0
        while (out.size < maxPkts && remaining > 0) {
            val delim = getLe32(buf, p)
            p += 4; remaining -= 4
            if (delim == 0) break // end of stream
            if (!Yaps.isValidDelimiter(delim)) {
                stats.rxBadDelimiter++
                log("YAPS invalid delimiter 0x%08x, discarding %d bytes".format(delim, remaining))
                break
            }
            val pktSize = Yaps.delimPktSize(table.reservedPageSize, delim)
            val totalLen = pktSize + Yaps.delimPadding(delim)
            if (pktSize < 0) throw YapsException("delimiter smaller than the reserved page size")
            val pkt = ByteArray(pktSize)
            if (totalLen <= remaining) {
                System.arraycopy(buf, p, pkt, 0, pktSize)
                p += totalLen; remaining -= totalLen
            } else {
                // The packet runs off the end of the window: the rest comes from ysl+4 ("avoid retry logic").
                val overhang = totalLen - remaining
                val head = remaining
                System.arraycopy(buf, p, pkt, 0, minOf(head, pktSize))
                val more = hw.dmRead(table.yslAddr + 4, overhang)
                System.arraycopy(more, 0, pkt, head, pktSize - head)
                buf = more; p = overhang; remaining = 0
            }
            out += FromChip(Yaps.delimPoolId(delim), pkt)
        }
        out to again
    }

    /** morse_yaps_read_pkt(), yaps.c:173-276: validate the skb header and route by channel. */
    private fun dispatch(pkt: FromChip) {
        stats.rxPkts++; stats.rxBytes += pkt.skb.size
        if (pkt.skb.size < SkbHeader.SIZE) { log("YAPS: runt packet (${pkt.skb.size} B) on queue ${pkt.queue}"); return }
        val hdr = SkbHeader.parse(pkt.skb)
        if (hdr.sync != SkbHeader.SYNC) {
            stats.rxBadSync++
            log("YAPS: bad skb sync 0x%02x (len=%d) on queue %d".format(hdr.sync, hdr.len, pkt.queue))
            return
        }
        if (validateChecksum && !SkbHeader.checksumValid(pkt.skb)) {
            stats.rxBadChecksum++
            // upstream still passes a corrupted TX status up (throughput drops otherwise), drops the rest
            if (hdr.channel != SkbChan.TX_STATUS) { log("YAPS: bad skb checksum on ${SkbChan.name(hdr.channel)}"); return }
        }
        val end = hdr.payloadOffset + hdr.len
        if (end > pkt.skb.size) { log("YAPS: skb header claims $end bytes, have ${pkt.skb.size}"); return }
        when (hdr.channel) {
            SkbChan.COMMAND -> {
                stats.rxCmd++
                sink?.onCommandPacket(pkt.skb.copyOfRange(hdr.payloadOffset, end))
            }
            SkbChan.DATA, SkbChan.NDP_FRAMES, SkbChan.TX_STATUS, SkbChan.DATA_NOACK, SkbChan.BEACON,
            SkbChan.MGMT, SkbChan.WIPHY, SkbChan.LOOPBACK -> sink?.onData(pkt.queue, hdr, pkt.skb)
            else -> log("YAPS: channel value error [${hdr.channel}]")
        }
    }

    companion object {
        /** MAX_PKTS_PER_TX_TXN, yaps.c:29 */
        const val MAX_PKTS_PER_TX_TXN = 16
        const val MAX_PKTS_PER_RX = 64
        private const val STATUS_READ_TIMEOUT_MS = 100L
    }
}
