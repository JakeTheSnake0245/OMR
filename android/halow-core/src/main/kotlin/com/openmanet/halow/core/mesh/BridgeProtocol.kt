// SPDX-License-Identifier: GPL-2.0-or-later
//
// Wire protocol between wpa_supplicant's `halow` driver backend (android/native/wpas/driver_halow.c) and
// halow-core. The two files are the two halves of one protocol: change them together.
//
//   frame = u32 length (bytes after this field, >= 4) | u16 type | u16 id | payload     (little-endian)
//
// Requests flow from wpa_supplicant to us; a request with a non-zero id is answered with RESP (i32 result,
// then an operation-specific payload). Events flow back unsolicited with id 0.
package com.openmanet.halow.core.mesh

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Bridge {
    const val VERSION = 1
    const val MAX_FRAME = 64 * 1024

    const val REQ_HELLO = 0x0001
    const val REQ_SET_S1G_CHANNEL = 0x0010
    const val REQ_SET_S1G_OP_CLASS = 0x0011
    const val REQ_SET_BSS_COLOR = 0x0012
    const val REQ_JOIN_MESH = 0x0020
    const val REQ_LEAVE_MESH = 0x0021
    const val REQ_SET_MESH_CONFIG = 0x0022
    const val REQ_MBCA_CONF = 0x0023
    const val REQ_SET_MESH_DYNAMIC_PEERING = 0x0024
    const val REQ_SEND_MLME = 0x0030
    const val REQ_STA_ADD = 0x0040
    const val REQ_STA_REMOVE = 0x0041
    const val REQ_STA_SET_FLAGS = 0x0042
    const val REQ_SET_KEY = 0x0050
    const val REQ_GET_SEQNUM = 0x0051
    const val REQ_CHANNEL_INFO = 0x0060
    const val REQ_PARAM_GET_SET = 0x0070

    const val RESP = 0x7fff
    const val EVT_RX_MGMT = 0x0100
    const val EVT_NEW_PEER = 0x0101
    const val EVT_TX_STATUS = 0x0102

    // wpa_driver_mesh_join_params.flags
    const val MESH_FLAG_USER_MPM = 0x1
    const val MESH_FLAG_DRIVER_MPM = 0x2
    const val MESH_FLAG_SAE_AUTH = 0x4
    const val MESH_FLAG_AMPE = 0x8
}

class BridgeFrame(val type: Int, val id: Int, val payload: ByteArray)

/** A malformed or truncated bridge message. */
class BridgeFormatException(message: String) : Exception(message)

object BridgeCodec {
    fun encode(f: BridgeFrame): ByteArray {
        val out = ByteBuffer.allocate(8 + f.payload.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(4 + f.payload.size).putShort(f.type.toShort()).putShort(f.id.toShort()).put(f.payload)
        return out.array()
    }

    /** Reads one frame; returns null on a clean end of stream before any byte of a frame. */
    fun read(input: InputStream): BridgeFrame? {
        val hdr = ByteArray(8)
        val first = input.read()
        if (first < 0) return null
        hdr[0] = first.toByte()
        readFully(input, hdr, 1, 7)
        val b = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val len = b.int
        if (len < 4 || len > Bridge.MAX_FRAME) throw BridgeFormatException("bad frame length $len")
        val type = b.short.toInt() and 0xFFFF
        val id = b.short.toInt() and 0xFFFF
        val payload = ByteArray(len - 4)
        readFully(input, payload, 0, payload.size)
        return BridgeFrame(type, id, payload)
    }

    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int) {
        var got = 0
        while (got < len) {
            val n = input.read(buf, off + got, len - got)
            if (n < 0) throw EOFException("bridge closed mid-frame")
            got += n
        }
    }

    fun response(id: Int, result: Int, payload: ByteArray = ByteArray(0)): BridgeFrame {
        val b = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(result).put(payload)
        return BridgeFrame(Bridge.RESP, id, b.array())
    }

    fun rxMgmtEvent(freqKhz: Int, rssiDbm: Int, frame: ByteArray): BridgeFrame {
        val b = ByteBuffer.allocate(10 + frame.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(freqKhz).putInt(rssiDbm).putShort(frame.size.toShort()).put(frame)
        return BridgeFrame(Bridge.EVT_RX_MGMT, 0, b.array())
    }

    fun newPeerEvent(addr: ByteArray, rssiDbm: Int, ies: ByteArray): BridgeFrame {
        require(addr.size == 6)
        val b = ByteBuffer.allocate(12 + ies.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put(addr).putInt(rssiDbm).putShort(ies.size.toShort()).put(ies)
        return BridgeFrame(Bridge.EVT_NEW_PEER, 0, b.array())
    }

    fun txStatusEvent(dst: ByteArray, acked: Boolean, frame: ByteArray): BridgeFrame {
        require(dst.size == 6)
        val b = ByteBuffer.allocate(9 + frame.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put(dst).put(if (acked) 1 else 0).putShort(frame.size.toShort()).put(frame)
        return BridgeFrame(Bridge.EVT_TX_STATUS, 0, b.array())
    }
}

/** Requests from wpa_supplicant's halow driver, decoded. */
sealed interface BridgeRequest {
    data class Hello(val version: Int, val ifname: String) : BridgeRequest
    data class SetS1gChannel(val freqKhz: Int, val opBwMhz: Int, val primBwMhz: Int, val prim1MhzIdx: Int) : BridgeRequest
    data class SetS1gOpClass(val opClass: Int, val primGlobalOpClass: Int) : BridgeRequest
    data class SetBssColor(val color: Int) : BridgeRequest
    class JoinMesh(
        val flags: Int,
        val beaconIntTu: Int,
        val dtimPeriod: Int,
        val confFlags: Int,
        val autoPlinks: Int,
        val peerLinkTimeout: Int,
        val maxPeerLinks: Int,
        val rssiThreshold: Int,
        val forwarding: Int,
        val noLearn: Int,
        val htOpMode: Int,
        val hwmpRootMode: Int,
        val gateAnnouncements: Int,
        val meshId: ByteArray,
        /** Elements wpa_supplicant wants in beacons/probe responses (the RSN element). */
        val ies: ByteArray,
        val basicRates: List<Int>,
    ) : BridgeRequest

    data object LeaveMesh : BridgeRequest
    class SetMeshConfig(val meshId: ByteArray, val beaconless: Boolean, val maxPlinks: Int) : BridgeRequest
    data class MbcaConf(
        val config: Int,
        val minBeaconGapMs: Int,
        val tbttAdjInterval: Int,
        val beaconTimingReportInterval: Int,
        val mbssStartScanDurationMs: Int,
    ) : BridgeRequest
    data class SetMeshDynamicPeering(val enabled: Boolean, val rssiMargin: Int, val blacklistTimeoutS: Long) : BridgeRequest
    class SendMlme(val freqMhz: Int, val noAck: Boolean, val waitMs: Long, val frame: ByteArray) : BridgeRequest
    class StaAdd(
        val addr: ByteArray,
        val aid: Int,
        val capability: Int,
        val listenInterval: Int,
        val flags: Long,
        val flagsMask: Long,
        val plinkState: Int,
        val peerAid: Int,
        val set: Boolean,
        val supportedRates: ByteArray,
    ) : BridgeRequest
    class StaRemove(val addr: ByteArray) : BridgeRequest
    class StaSetFlags(val addr: ByteArray, val total: Long, val or: Long, val and: Long) : BridgeRequest
    class SetKey(
        val alg: Int,
        val addr: ByteArray?,
        val keyIdx: Int,
        val setTx: Boolean,
        val keyFlag: Int,
        val seq: ByteArray,
        val key: ByteArray,
    ) : BridgeRequest
    class GetSeqnum(val addr: ByteArray?, val idx: Int) : BridgeRequest
    data object ChannelInfo : BridgeRequest

    /** Morse generic parameter get/set (morse_cmd_param_id); [action] 0 = set, 1 = get. */
    data class ParamGetSet(val paramId: Int, val action: Int, val value: Long) : BridgeRequest
    data class Unknown(val type: Int) : BridgeRequest

    companion object {
        fun parse(f: BridgeFrame): BridgeRequest {
            val b = ByteBuffer.wrap(f.payload).order(ByteOrder.LITTLE_ENDIAN)
            try {
                return when (f.type) {
                    Bridge.REQ_HELLO -> Hello(u16(b), String(bytes(b, b.remaining()), Charsets.ISO_8859_1))
                    Bridge.REQ_SET_S1G_CHANNEL -> SetS1gChannel(b.int, b.int, u8(b), u8(b))
                    Bridge.REQ_SET_S1G_OP_CLASS -> SetS1gOpClass(u8(b), u8(b))
                    Bridge.REQ_SET_BSS_COLOR -> SetBssColor(u8(b))
                    Bridge.REQ_JOIN_MESH -> parseJoin(b)
                    Bridge.REQ_LEAVE_MESH -> LeaveMesh
                    Bridge.REQ_SET_MESH_CONFIG -> {
                        val id = bytes(b, u8(b))
                        SetMeshConfig(id, u8(b) != 0, u8(b))
                    }
                    Bridge.REQ_MBCA_CONF -> MbcaConf(u8(b), u8(b), u8(b), u8(b), u16(b))
                    Bridge.REQ_SET_MESH_DYNAMIC_PEERING -> SetMeshDynamicPeering(u8(b) != 0, u8(b), u32(b))
                    Bridge.REQ_SEND_MLME -> {
                        val freq = b.int
                        val noack = u8(b) != 0
                        val wait = u32(b)
                        SendMlme(freq, noack, wait, bytes(b, u16(b)))
                    }
                    Bridge.REQ_STA_ADD -> {
                        val addr = bytes(b, 6)
                        val aid = u16(b)
                        val cap = u16(b)
                        val listen = u16(b)
                        val flags = u32(b)
                        val mask = u32(b)
                        val plink = u8(b)
                        val peerAid = u16(b)
                        val set = u8(b) != 0
                        StaAdd(addr, aid, cap, listen, flags, mask, plink, peerAid, set, bytes(b, u8(b)))
                    }
                    Bridge.REQ_STA_REMOVE -> StaRemove(bytes(b, 6))
                    Bridge.REQ_STA_SET_FLAGS -> StaSetFlags(bytes(b, 6), u32(b), u32(b), u32(b))
                    Bridge.REQ_SET_KEY -> {
                        val alg = u8(b)
                        val hasAddr = u8(b) != 0
                        val addr = bytes(b, 6)
                        val idx = b.int
                        val setTx = b.int != 0
                        val keyFlag = b.int
                        val seq = bytes(b, u8(b))
                        val key = bytes(b, u8(b))
                        SetKey(alg, if (hasAddr) addr else null, idx, setTx, keyFlag, seq, key)
                    }
                    Bridge.REQ_GET_SEQNUM -> {
                        val hasAddr = u8(b) != 0
                        val addr = bytes(b, 6)
                        GetSeqnum(if (hasAddr) addr else null, b.int)
                    }
                    Bridge.REQ_CHANNEL_INFO -> ChannelInfo
                    Bridge.REQ_PARAM_GET_SET -> ParamGetSet(b.int, b.int, u32(b))
                    else -> Unknown(f.type)
                }
            } catch (e: java.nio.BufferUnderflowException) {
                throw BridgeFormatException("truncated request 0x%04x (${f.payload.size} bytes)".format(f.type))
            }
        }

        private fun parseJoin(b: ByteBuffer): JoinMesh {
            val flags = b.int
            val beaconInt = u16(b)
            val dtim = u16(b)
            val confFlags = b.int
            val autoPlinks = b.int
            val plTimeout = b.int
            val maxLinks = b.int
            val rssi = b.int
            val fwd = b.int
            val noLearn = b.int
            val htOp = u16(b)
            val root = b.int
            val gate = b.int
            val meshId = bytes(b, u8(b))
            val ies = bytes(b, u16(b))
            val nRates = u8(b)
            val rates = List(nRates) { u16(b) }
            return JoinMesh(flags, beaconInt, dtim, confFlags, autoPlinks, plTimeout, maxLinks, rssi, fwd, noLearn, htOp, root, gate, meshId, ies, rates)
        }

        private fun u8(b: ByteBuffer) = b.get().toInt() and 0xFF
        private fun u16(b: ByteBuffer) = b.short.toInt() and 0xFFFF
        private fun u32(b: ByteBuffer) = b.int.toLong() and 0xFFFFFFFFL
        private fun bytes(b: ByteBuffer, n: Int) = ByteArray(n).also { b.get(it) }
    }
}
