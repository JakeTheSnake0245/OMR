// SPDX-License-Identifier: GPL-2.0-or-later
//
// Host ↔ firmware command channel. Port of morse_cmd_tx() (command.c:144-266), the response matching in
// the CMD_RESP path (command.c:690-735), struct morse_cmd_header (morse_commands.h:249-256) and the
// command ids (morse_commands.h:30-165) — morse_driver tag mm8108-2.2.3.
package com.openmanet.halow.core.hostif

import com.openmanet.halow.core.chip.Clock
import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.getLe32
import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.putLe32
import com.openmanet.halow.core.yaps.SkbChan
import com.openmanet.halow.core.yaps.SkbHeader
import com.openmanet.halow.core.yaps.Yaps
import com.openmanet.halow.core.yaps.YapsEngine
import com.openmanet.halow.core.yaps.YapsSink
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object Cmd {
    // enum morse_cmd_id (subset)
    const val SET_CHANNEL = 0x0001
    const val GET_VERSION = 0x0002
    const val SET_TXPOWER = 0x0003
    const val ADD_INTERFACE = 0x0004
    const val REMOVE_INTERFACE = 0x0005
    const val BSS_CONFIG = 0x0006
    const val INSTALL_KEY = 0x000A
    const val DISABLE_KEY = 0x000B
    const val GET_CHANNEL_FULL = 0x0013
    const val HEALTH_CHECK = 0x0019
    const val GET_CHANNEL = 0x001D
    const val GET_MAX_TXPOWER = 0x0024
    const val GET_CAPABILITIES = 0x0025

    // MORSE_CMD_TYPE_*: bit flags in morse_cmd_header.flags
    const val TYPE_REQ = 1 shl 0
    const val TYPE_RESP = 1 shl 1
    const val TYPE_EVT = 1 shl 2

    /** sizeof(struct morse_cmd_header) */
    const val HEADER_SIZE = 12

    // host_id = (sequence << 4) | retry
    const val HOST_ID_SEQ_MAX = 0xFFF
    const val HOST_ID_SEQ_SHIFT = 4
    const val HOST_ID_SEQ_MASK = 0xFFF0
    const val HOST_ID_RETRY_MASK = 0x000F

    /** MM_CMD_DEFAULT_TIMEOUT_MS, command.c:42 */
    const val DEFAULT_TIMEOUT_MS = 600L

    /** MM_MAX_COMMAND_RETRY, command.c:37 (attempts, not extra retries) */
    const val MAX_ATTEMPTS = 2

    fun name(id: Int) = when (id) {
        SET_CHANNEL -> "SET_CHANNEL"; GET_VERSION -> "GET_VERSION"; SET_TXPOWER -> "SET_TXPOWER"
        ADD_INTERFACE -> "ADD_INTERFACE"; REMOVE_INTERFACE -> "REMOVE_INTERFACE"; BSS_CONFIG -> "BSS_CONFIG"
        INSTALL_KEY -> "INSTALL_KEY"; DISABLE_KEY -> "DISABLE_KEY"; GET_CHANNEL_FULL -> "GET_CHANNEL_FULL"
        HEALTH_CHECK -> "HEALTH_CHECK"; GET_CHANNEL -> "GET_CHANNEL"; GET_MAX_TXPOWER -> "GET_MAX_TXPOWER"
        GET_CAPABILITIES -> "GET_CAPABILITIES"
        else -> "0x%04x".format(id)
    }
}

class CommandException(message: String, val status: Int = 0) : Exception(message)

/** A command response: the id it answers, the firmware's status word (0 = success), and the body after it. */
class CommandResponse(val messageId: Int, val hostId: Int, val status: Int, val body: ByteArray, val vifId: Int = 0) {
    fun requireOk(what: String): CommandResponse {
        if (status != 0) throw CommandException("$what failed with firmware status $status (0x%x)".format(status), status)
        return this
    }
}

class CommandChannel(
    private val yaps: YapsEngine,
    private val clock: Clock,
    private val log: (String) -> Unit = {},
) : YapsSink {

    private class Pending(val messageId: Int, val hostId: Int) {
        @Volatile var response: CommandResponse? = null
    }

    private val cmdWait = ReentrantLock() // mors->cmd_wait: one command in flight at a time
    @Volatile private var pending: Pending? = null
    private var seq = 0

    /** Unsolicited firmware events (command header flags EVT): message id and body. */
    @Volatile var onEvent: ((messageId: Int, vifId: Int, body: ByteArray) -> Unit)? = null

    /** Received data/management frames and TX status, passed straight through. */
    @Volatile var onDataFrame: ((queue: Int, header: SkbHeader, skb: ByteArray) -> Unit)? = null

    var lateResponses = 0L
        private set

    /**
     * Send a command and wait for its response, retrying once on timeout exactly like morse_cmd_tx
     * (the retry counter goes in the low nibble of host_id; the firmware silently drops a duplicate).
     * While waiting this drives [YapsEngine.service] itself, so it works with or without interrupts.
     */
    fun call(
        messageId: Int,
        payload: ByteArray = ByteArray(0),
        vifId: Int = 0,
        timeoutMs: Long = Cmd.DEFAULT_TIMEOUT_MS,
    ): CommandResponse = cmdWait.withLock {
        seq = if (seq + 1 > Cmd.HOST_ID_SEQ_MAX) 1 else seq + 1
        for (attempt in 0 until Cmd.MAX_ATTEMPTS) {
            val hostId = (seq shl Cmd.HOST_ID_SEQ_SHIFT) or attempt
            val p = Pending(messageId, hostId)
            pending = p
            val cmd = ByteArray(Cmd.HEADER_SIZE + payload.size)
            putHeader(cmd, Cmd.TYPE_REQ, messageId, payload.size, hostId, vifId)
            System.arraycopy(payload, 0, cmd, Cmd.HEADER_SIZE, payload.size)
            yaps.enqueue(Yaps.CMD_Q, SkbHeader.txPacket(SkbChan.COMMAND, cmd))

            val deadline = clock.nowMs() + timeoutMs
            while (p.response == null && clock.nowMs() < deadline) {
                yaps.service()
                if (p.response != null) break
                clock.sleepMs(POLL_MS)
            }
            pending = null
            p.response?.let { return@withLock it }
            log("command ${Cmd.name(messageId)}:%04x timed out after %d ms (attempt %d/%d)".format(hostId, timeoutMs, attempt + 1, Cmd.MAX_ATTEMPTS))
        }
        throw CommandException("command ${Cmd.name(messageId)} timed out", -ETIMEDOUT)
    }

    /** GET_VERSION → the firmware's version string (at most 128 bytes). */
    fun getVersion(): String {
        val r = call(Cmd.GET_VERSION).requireOk("GET_VERSION")
        if (r.body.size < 4) throw CommandException("GET_VERSION response too short (${r.body.size})")
        val len = getLe32(r.body, 0).coerceIn(0, r.body.size - 4)
        return String(r.body, 4, len, Charsets.ISO_8859_1).trimEnd('\u0000')
    }

    /** HEALTH_CHECK: success means the firmware's command loop is alive (morse_cmd_health_check, command.c:2211). */
    fun healthCheck(timeoutMs: Long = HEALTH_CHECK_TIMEOUT_MS) {
        call(Cmd.HEALTH_CHECK, timeoutMs = timeoutMs).requireOk("HEALTH_CHECK")
    }

    // --- YapsSink --------------------------------------------------------------------------------------

    override fun onCommandPacket(payload: ByteArray) {
        if (payload.size < Cmd.HEADER_SIZE) { log("command packet too short (${payload.size})"); return }
        val flags = u16(payload, 0)
        val messageId = u16(payload, 2)
        val len = u16(payload, 4)
        val hostId = u16(payload, 6)
        val vifId = u16(payload, 8)
        val body = payload.copyOfRange(Cmd.HEADER_SIZE, minOf(payload.size, Cmd.HEADER_SIZE + len))

        if (flags and Cmd.TYPE_EVT != 0) {
            onEvent?.invoke(messageId, vifId, body) ?: log("event 0x%04x (%d bytes)".format(messageId, body.size))
            return
        }
        if (flags and Cmd.TYPE_RESP == 0) { log("ignoring command packet with flags 0x%x".format(flags)); return }

        val p = pending
        // command.c:709 — a late response for a command that already timed out is just dropped
        if (p == null || p.messageId != messageId || (p.hostId and Cmd.HOST_ID_SEQ_MASK) != (hostId and Cmd.HOST_ID_SEQ_MASK)) {
            lateResponses++
            log("late/unmatched response 0x%04x:%04x".format(messageId, hostId))
            return
        }
        if (body.size < 4) { log("response 0x%04x too short for a status word".format(messageId)); return }
        p.response = CommandResponse(messageId, hostId, getLe32(body, 0), body.copyOfRange(4, body.size), vifId)
    }

    override fun onData(queue: Int, header: SkbHeader, skb: ByteArray) {
        onDataFrame?.invoke(queue, header, skb)
    }

    companion object {
        private const val POLL_MS = 2L
        private const val ETIMEDOUT = 110

        /** MM_CMD_HEALTH_CHECK_TIMEOUT_MS, command.c:44 */
        const val HEALTH_CHECK_TIMEOUT_MS = 1000L

        fun putHeader(dst: ByteArray, flags: Int, messageId: Int, bodyLen: Int, hostId: Int, vifId: Int) {
            fun p16(o: Int, v: Int) { dst[o] = v.toByte(); dst[o + 1] = (v shr 8).toByte() }
            p16(0, flags); p16(2, messageId); p16(4, bodyLen); p16(6, hostId); p16(8, vifId); p16(10, 0)
        }

        private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

        /** A complete response command (header + status + body), as the chip would send it. */
        fun responseBytes(messageId: Int, hostId: Int, vifId: Int, status: Int, body: ByteArray = ByteArray(0)): ByteArray {
            val out = ByteArray(Cmd.HEADER_SIZE + 4 + body.size)
            putHeader(out, Cmd.TYPE_RESP, messageId, 4 + body.size, hostId, vifId)
            putLe32(out, Cmd.HEADER_SIZE, status)
            System.arraycopy(body, 0, out, Cmd.HEADER_SIZE + 4, body.size)
            return out
        }
    }
}
