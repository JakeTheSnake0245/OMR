// SPDX-License-Identifier: GPL-2.0-or-later
//
// halow-core's end of the wpa_supplicant bridge (see BridgeProtocol.kt and android/native/wpas/driver_halow.c):
// reads driver requests, applies them to the [MeshVif], and pushes the mesh point's events back.
package com.openmanet.halow.core.mesh

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

class WpasBridgeServer(
    private val vif: MeshVif,
    private val log: (String) -> Unit = {},
    /** Called when the supplicant's driver says hello — it has finished reading its configuration by then. */
    private val onHello: () -> Unit = {},
) : MeshVif.Listener {

    private var out: OutputStream? = null
    private val outLock = Any()

    /** Serves one connection until it closes. The vif's mesh is left when the supplicant goes away. */
    fun serve(input: InputStream, output: OutputStream) {
        out = output
        vif.listener = this
        try {
            while (true) {
                val frame = try {
                    BridgeCodec.read(input)
                } catch (e: EOFException) {
                    null
                } ?: break
                handle(frame)
            }
        } finally {
            vif.listener = null
            runCatching { vif.leave() }
            out = null
            log("bridge: supplicant disconnected")
        }
    }

    private fun handle(frame: BridgeFrame) {
        val req = try {
            BridgeRequest.parse(frame)
        } catch (e: BridgeFormatException) {
            log("bridge: ${e.message}")
            reply(frame, -22) // EINVAL
            return
        }
        val result = try {
            apply(req, frame)
        } catch (e: Exception) {
            log("bridge: ${req::class.simpleName} failed: ${e.message}")
            Reply(-5) // EIO
        }
        reply(frame, result.code, result.payload)
    }

    private class Reply(val code: Int, val payload: ByteArray = ByteArray(0))

    private fun apply(req: BridgeRequest, raw: BridgeFrame): Reply =
        when (req) {
            is BridgeRequest.Hello -> {
                if (req.version != Bridge.VERSION) {
                    log("bridge: protocol version ${req.version}, expected ${Bridge.VERSION}")
                    Reply(-71) // EPROTO
                } else {
                    log("bridge: supplicant connected for ${req.ifname}")
                    runCatching(onHello)
                    Reply(0, vif.macAddress)
                }
            }
            is BridgeRequest.SetS1gChannel -> { vif.setChannel(req.freqKhz, req.opBwMhz, req.primBwMhz, req.prim1MhzIdx); Reply(0) }
            is BridgeRequest.SetS1gOpClass -> { vif.setOpClass(req.opClass, req.primGlobalOpClass); Reply(0) }
            is BridgeRequest.SetBssColor -> Reply(0)
            is BridgeRequest.JoinMesh -> { vif.join(req); Reply(0) }
            is BridgeRequest.LeaveMesh -> { vif.leave(); Reply(0) }
            is BridgeRequest.SetMeshConfig -> { vif.setMeshConfig(req.meshId, req.maxPlinks); Reply(0) }
            is BridgeRequest.MbcaConf -> { vif.setMbca(req); Reply(0) }
            is BridgeRequest.SetMeshDynamicPeering -> Reply(0)
            is BridgeRequest.SendMlme -> { vif.sendMgmt(req.frame); Reply(0) }
            is BridgeRequest.StaAdd -> { vif.stationUpdate(req.addr, req.plinkState); Reply(0) }
            is BridgeRequest.StaRemove -> { log("bridge: sta_remove ${hex(req.addr)}"); vif.stationRemove(req.addr); Reply(0) }
            is BridgeRequest.StaSetFlags -> Reply(0) // authorization follows the peer-link state in sta_add
            is BridgeRequest.SetKey -> {
                // key indices and kinds only: never the key
                val what = vif.installKey(req.alg, req.addr, req.keyIdx, req.keyFlag, req.seq, req.key)
                log("bridge: set_key alg=${req.alg} idx=${req.keyIdx}: $what")
                Reply(0)
            }
            is BridgeRequest.GetSeqnum -> Reply(0, vif.keys.seqnum(req.addr, req.idx))
            is BridgeRequest.ChannelInfo -> Reply(0)
            // Generic firmware parameters are only touched by the channelization-scheme logic for multi-scheme
            // countries (AU); nothing the mesh point needs, and silently accepting a write would hide a bug.
            is BridgeRequest.ParamGetSet -> { log("bridge: param ${req.paramId} action ${req.action}: not supported"); Reply(-95) }
            is BridgeRequest.Unknown -> { log("bridge: unknown request 0x%04x".format(req.type)); Reply(-38) } // ENOSYS
        }

    private fun reply(request: BridgeFrame, code: Int, payload: ByteArray = ByteArray(0)) {
        if (request.id == 0) return // fire-and-forget
        write(BridgeCodec.response(request.id, code, payload))
    }

    private fun write(f: BridgeFrame) {
        val o = out ?: return
        synchronized(outLock) {
            try {
                o.write(BridgeCodec.encode(f))
                o.flush()
            } catch (e: java.io.IOException) {
                log("bridge: write failed: ${e.message}")
            }
        }
    }

    // --- events from the mesh vif --------------------------------------------------------------------------

    override fun onPeerCandidate(addr: ByteArray, rssiDbm: Int, ies: ByteArray) {
        write(BridgeCodec.newPeerEvent(addr, rssiDbm, ies))
    }

    override fun onMgmtFrame(freqKhz: Int, rssiDbm: Int, frame: ByteArray) {
        write(BridgeCodec.rxMgmtEvent(freqKhz, rssiDbm, frame))
    }

    private fun hex(b: ByteArray) = b.joinToString(":") { "%02x".format(it) }
}
