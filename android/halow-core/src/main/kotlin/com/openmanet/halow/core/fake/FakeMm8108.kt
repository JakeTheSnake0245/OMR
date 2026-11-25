// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.fake

import com.openmanet.halow.core.chip.HostTable
import com.openmanet.halow.core.hostif.Cmd
import com.openmanet.halow.core.hostif.CommandChannel
import com.openmanet.halow.core.yaps.SkbChan
import com.openmanet.halow.core.yaps.SkbHeader
import com.openmanet.halow.core.yaps.Yaps
import com.openmanet.halow.core.yaps.YapsStatus
import com.openmanet.halow.core.yaps.YapsTable
import com.openmanet.halow.core.chip.MemAccess
import com.openmanet.halow.core.chip.Mm81xx
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.usb.MorseUsbCommand

/**
 * Behavioural model of an MM8108 *as seen through the memory interface*, layered on [FakeMorseDevice]:
 * digital reset, firmware boot after the MSI trigger, the host/extended host tables, the
 * memory-access restriction handshake, INT1 status/clear, and OTP reads. It encodes only what the
 * Linux driver relies on (see docs/P1-design.md); real silicon timing is not modelled.
 */
class FakeMm8108(
    private val dev: FakeMorseDevice,
    chipId: Int = Mm81xx.MM8108B2_ID,
) {
    // --- scenario knobs ---------------------------------------------------------------------
    var hostTableAddr = 0x00150000
    var extTableAddr = 0x00150100
    var restrictAfterBoot = true
    /** Number of host-table-pointer reads that return 0 after the MSI trigger (slow boot). */
    var hostTablePtrDelayPolls = 0
    /** The first N boot attempts never publish a host table pointer. */
    var failBootAttempts = 0
    var magic = HostTable.MAGIC
    var fwSemverMajor = 57
    var fwSemverMinor = 20
    var fwSemverPatch = 0
    var firmwareFlags = HostTable.FW_FLAG_SUPPORT_S1G or HostTable.FW_FLAG_SUPPORT_FULLMAC_REPORT
    var bootCode: Int? = HostTable.BOOT_CODE_COMPLETE
    var macAddress = byteArrayOf(0x0C, 0xBF.toByte(), 0x74, 0x11, 0x22, 0x33)
    var includeExtendedTable = true
    var otpBoardType = 0x0808
    var otpCountryWord = 0 // 0 = unset
    var denyMemRequests = false
    var ignoreMemRequests = false
    /** OTP AUTO_RD_START stays busy for this many polls. */
    var otpBusyPolls = 1
    /** If true, writes and reads outside the granted/fixed windows while restricted are recorded and corrupted. */
    var enforceRestriction = true

    // --- YAPS / command channel -------------------------------------------------------------------
    /** The YAPS table exactly as the real MM8108B2 / mm8108-2.2.3 firmware published it (read on hardware). */
    var yapsTable = YapsTable(
        flags = 0, yslAddr = 0x00170000, ydsAddr = 0x00170000, statusRegsAddr = 0x00178000,
        tcTxPoolSize = 360, fcRxPoolSize = 432, tcCmdPoolSize = 8, tcBeaconPoolSize = 0, tcMgmtPoolSize = 8,
        fcRespPoolSize = 18, fcTxStsPoolSize = 9, fcAuxPoolSize = 17,
        tcTxQSize = 32, tcCmdQSize = 4, tcBeaconQSize = 2, tcMgmtQSize = 6, fcQSize = 32, fcDoneQSize = 0,
        reservedPageSize = 256,
    )
    /** Firmware stamps an XOR checksum in every skb header it sends (extended host table tag 2). */
    var checksumEnabled = true
    var versionString = "rel_mm8108_2_2_3_2026_Oct_13"
    /** Pages free in each to-chip pool as reported in the status registers (small values test back-pressure). */
    var poolPages = 1000
    /** Swallow the next N commands without answering (timeout/retry tests). */
    var dropNextCommands = 0
    /** Send the next response with a corrupted checksum. */
    var corruptNextResponse = false
    var nextVif = 0
    /**
     * The power the firmware has now, in qdBm. Like the real firmware it keeps the last SET_TXPOWER across a channel
     * change and answers SET_CHANNEL with it, so a test can leave a low power behind.
     */
    var txPowerQdbm = 108 // 27 dBm
    /** The most the firmware will apply here (what its calibration file and the country allow): SET_TXPOWER is cut to it. */
    var maxTxPowerQdbm = 108
    /** What GET_CAPABILITIES reports; the default is a typical 8 MHz-capable single-stream MM81xx. */
    var capabilities = com.openmanet.halow.core.s1g.ChipCapabilities.of(
        com.openmanet.halow.core.s1g.Cap.MHZ_2, com.openmanet.halow.core.s1g.Cap.MHZ_4, com.openmanet.halow.core.s1g.Cap.MHZ_8,
        com.openmanet.halow.core.s1g.Cap.SGI, com.openmanet.halow.core.s1g.Cap.AMPDU, com.openmanet.halow.core.s1g.Cap.AMSDU,
        com.openmanet.halow.core.s1g.Cap.STA_TYPE_NON_SENSOR, ampduMss = 4, maxAmpduExp = 3,
    )
    /** Status word returned for commands the fake does not know. */
    var unknownCommandStatus = 0

    class SeenCommand(val messageId: Int, val hostId: Int, val vifId: Int, val body: ByteArray)
    val commandsSeen = ArrayList<SeenCommand>()
    var delimiterCrcFailures = 0
        private set
    val packetsReceived = ArrayList<Pair<Int, ByteArray>>() // (queue, skb) for non-command queues
    private val fcQueue = ArrayDeque<Pair<Int, ByteArray>>()
    private var ydsBuf = ByteArray(0)
    private var ydsParsed = 0

    // --- observations -----------------------------------------------------------------------
    /** dm writes of > 4 bytes, in order (segments and BCF show up here). */
    val bulkWrites = ArrayList<Pair<Int, ByteArray>>()
    var bootAddress = 0
        private set
    var securityManifestPtr = 0
        private set
    var bootAttempts = 0
        private set
    var booted = false
        private set
    var restricted = false
        private set
    val violations = ArrayList<String>()
    val memRequests = ArrayList<Pair<Long, Long>>() // (address, size)
    var otpPowered = false
        private set

    private var triggered = false
    private var pollsLeft = 0
    private var pendingIrq = 0
    private var grantedStart = 0L
    private var grantedEnd = 0L
    private var otpPa = 0
    private var otpBusy = 0

    init {
        dev.setChipId(chipId)
        dev.writeHook = ::onWrite
        dev.readHook = ::onRead
        dev.resetHook = ::onReset
    }

    fun raiseIrq(bits: Int) { pendingIrq = pendingIrq or bits }

    /** Put the chip straight into the "memory access restricted" state, as it is after firmware boot. */
    fun enterRestrictedState() {
        restricted = true
        grantedStart = 0; grantedEnd = 0
        dev.poke32(MemAccess.REG_STATE, MemAccess.STATE_RESTRICTED)
    }

    fun setStateRegister(v: Int) = dev.poke32(MemAccess.REG_STATE, v)

    /** Total simulated semver word published in the host table. */
    private fun semverWord() = (fwSemverMajor shl 22) or (fwSemverMinor shl 10) or fwSemverPatch

    private fun onReset() {
        booted = false; triggered = false; restricted = false; pollsLeft = 0
        grantedStart = 0; grantedEnd = 0; bootAddress = 0; pendingIrq = 0; otpPowered = false
        dev.poke32(MorseHw.MANIFEST_PTR_ADDR, 0)
        dev.poke32(MemAccess.REG_STATE, 0)
    }

    private fun isFixed(a: Long, len: Int): Boolean =
        (a >= 0x20AC && a + len <= 0x20B0) || (a >= 0x3C00 && a + len <= 0x3C70)

    private fun checkAccess(kind: String, address: Int, len: Int) {
        if (!enforceRestriction || !restricted) return
        val a = address.toLong() and 0xFFFFFFFFL
        if (isFixed(a, len)) return
        if (a >= grantedStart && a + len <= grantedEnd) return
        violations += "$kind 0x%08X+%d while restricted and not granted".format(address, len)
    }

    private fun onWrite(address: Int, data: ByteArray) {
        checkAccess("write", address, data.size)
        if (data.size > 4) bulkWrites += address to data

        if (booted && address >= yapsTable.ydsAddr && address < yapsTable.ydsAddr + Yaps.WINDOW_BYTES) {
            handleYds(address - yapsTable.ydsAddr, data)
            return
        }

        val v = if (data.size >= 4) MorseUsbCommand.getLe32(data, 0) else 0
        when (address) {
            MorseHw.BOOT_ADDR_REG -> bootAddress = v
            MorseHw.SECURITY_MANIFEST_PTR_ADDR -> securityManifestPtr = v
            MorseHw.MSI_ADDR -> if (v == 1) trigger()
            MemAccess.REG_TRGR2_SET -> if (v and 1 != 0) evaluateMemRequest()
            MorseHw.INT1_CLR -> pendingIrq = pendingIrq and v.inv()
            MorseHw.OTP_PA -> otpPa = v
            MorseHw.OTP_PDSTB -> otpPowered = v == 1
            MorseHw.OTP_AUTO_RD_START -> if (v and 1 != 0) {
                otpBusy = otpBusyPolls
                dev.poke32(MorseHw.OTP_PDOUT, when (otpPa) {
                    MorseHw.OTP_BOARD_TYPE_BANK -> otpBoardType
                    MorseHw.OTP_COUNTRY_BANK -> otpCountryWord
                    else -> 0
                })
            }
        }
    }

    private fun onRead(address: Int, length: Int): ByteArray? {
        checkAccess("read", address, length)
        if (enforceRestriction && restricted) {
            val a = address.toLong() and 0xFFFFFFFFL
            if (!isFixed(a, length) && !(a >= grantedStart && a + length <= grantedEnd)) return ByteArray(length) { 0xFF.toByte() }
        }
        if (booted && address >= yapsTable.yslAddr && address < yapsTable.yslAddr + Yaps.WINDOW_BYTES) {
            return serveYsl(address - yapsTable.yslAddr, length)
        }
        return when (address) {
            MorseHw.MANIFEST_PTR_ADDR -> {
                if (triggered && !booted) {
                    if (pollsLeft > 0) { pollsLeft--; le32(0) } else { completeBoot(); le32(hostTableAddr) }
                } else null
            }
            MorseHw.OTP_AUTO_RD_START -> {
                val cur = MorseUsbCommand.getLe32(dev.peek(address, 4), 0)
                val busy = if (otpBusy > 0) { otpBusy--; 1 } else 0
                le32((cur and 1.inv()) or busy)
            }
            MorseHw.INT1_STS -> le32(pendingIrq)
            else -> null
        }
    }

    private fun trigger() {
        triggered = true
        bootAttempts++
        if (bootAddress == 0 || bulkWrites.isEmpty()) { triggered = false; return } // nothing loaded: chip stays in ROM
        if (bootAttempts <= failBootAttempts) { triggered = false; return }       // simulated boot failure
        pollsLeft = hostTablePtrDelayPolls
    }

    private fun completeBoot() {
        booted = true
        // struct host_table (hw.h:218)
        dev.poke32(hostTableAddr + HostTable.OFF_MAGIC, magic)
        dev.poke32(hostTableAddr + HostTable.OFF_FW_VERSION, semverWord())
        dev.poke32(hostTableAddr + HostTable.OFF_HOST_FLAGS, 0)
        dev.poke32(hostTableAddr + HostTable.OFF_FIRMWARE_FLAGS, firmwareFlags)
        dev.poke32(hostTableAddr + HostTable.OFF_EXT_HOST_TABLE_ADDR, if (includeExtendedTable) extTableAddr else 0)
        if (includeExtendedTable) dev.poke(extTableAddr, buildExtendedTable())
        dev.poke32(MorseHw.MANIFEST_PTR_ADDR, hostTableAddr)
        fcQueue.clear(); ydsBuf = ByteArray(0); ydsParsed = 0; delimiterCrcFailures = 0
        refreshStatusRegs()
        if (restrictAfterBoot) {
            restricted = true
            dev.poke32(MemAccess.REG_STATE, MemAccess.STATE_RESTRICTED)
        }
    }

    private fun evaluateMemRequest() {
        val a = MorseUsbCommand.getLe32(dev.peek(MemAccess.REG_ADDR, 4), 0).toLong() and 0xFFFFFFFFL
        val s = MorseUsbCommand.getLe32(dev.peek(MemAccess.REG_SIZE, 4), 0).toLong() and 0xFFFFFFFFL
        memRequests += a to s
        when {
            ignoreMemRequests -> Unit // status stays STARTED -> host times out
            denyMemRequests -> dev.poke32(MemAccess.REG_STATUS, MemAccess.REQUEST_DENIED)
            else -> {
                grantedStart = a; grantedEnd = a + s
                dev.poke32(MemAccess.REG_STATUS, MemAccess.REQUEST_GRANTED)
            }
        }
    }

    /** A plausible extended host table: MAC, S1G caps, YAPS table, boot code, crash info. */
    fun buildExtendedTable(): ByteArray {
        val tlvs = ArrayList<ByteArray>()
        fun tlv(tag: Int, body: ByteArray): ByteArray {
            val b = ByteArray(4 + body.size)
            b[0] = tag.toByte(); b[1] = (tag shr 8).toByte()
            b[2] = (4 + body.size).toByte(); b[3] = ((4 + body.size) shr 8).toByte()
            System.arraycopy(body, 0, b, 4, body.size)
            return b
        }
        fun u32s(vararg v: Int) = ByteArray(4 * v.size).also { out -> v.forEachIndexed { i, x -> MorseUsbCommand.putLe32(out, 4 * i, x) } }

        // tag 0: S1G capabilities: 4 flag words + 5 bytes
        tlvs += tlv(0, u32s(0x11, 0x22, 0x33, 0x44) + byteArrayOf(5, 1, 2, 4, 3))
        tlvs += tlv(1, u32s(0x00180000))                         // bypass tx status
        tlvs += tlv(2, byteArrayOf(if (checksumEnabled) 1 else 0)) // skb checksum
        tlvs += tlv(3, YapsTable.encode(yapsTable))              // YAPS table
        tlvs += tlv(5, u32s(0x00180100))                         // bypass cmd resp
        tlvs += tlv(7, u32s(8))                                  // max AP STAs
        bootCode?.let { tlvs += tlv(8, byteArrayOf(it.toByte())) }
        tlvs += tlv(9, u32s(0x00190000, 0x400))                  // crash info
        tlvs += tlv(0x7777, byteArrayOf(1, 2, 3, 4))             // unknown tag: must be skipped

        val body = tlvs.fold(ByteArray(0)) { acc, t -> acc + t }
        val total = 10 + body.size
        val out = ByteArray(total)
        MorseUsbCommand.putLe32(out, 0, total)
        System.arraycopy(macAddress, 0, out, 4, 6)
        System.arraycopy(body, 0, out, 10, body.size)
        return out
    }


    // --- YAPS emulation -----------------------------------------------------------------------------

    /** Rewrite the 72-byte status block the host reads: pool pages, queue depths, and what is waiting. */
    private fun refreshStatusRegs() {
        val w = IntArray(YapsStatus.WORDS)
        for (i in 0..7) w[i] = poolPages          // pool pages (tc tx/cmd/bcn/mgmt, fc rx/resp/sts/aux)
        w[12] = fcQueue.size                       // fc_num_pkts
        w[14] = fcStream().size                    // fc_rx_bytes_in_queue (delimiters included)
        w[15] = if (delimiterCrcFailures > 0) 1 else 0
        dev.poke(yapsTable.statusRegsAddr, YapsStatus.encode(w))
    }

    private fun fcStream(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for ((pool, pkt) in fcQueue) {
            val padded = pkt.size + Yaps.calcPadding(pkt.size)
            out.write(le32(Yaps.delimiter(yapsTable.reservedPageSize, padded, pool, false)))
            out.write(pkt)
            repeat(padded - pkt.size) { out.write(0) }
        }
        return out.toByteArray()
    }

    /** A READ of the YSL window: hand over the stream and free the packets that were fully read. */
    private fun serveYsl(offset: Int, length: Int): ByteArray {
        val stream = fcStream()
        val out = ByteArray(length)
        val from = if (offset == 0) 0 else offset
        System.arraycopy(stream, from, out, 0, maxOf(0, minOf(length, stream.size - from)))
        if (offset == 0) {
            var consumed = 0
            while (fcQueue.isNotEmpty()) {
                val (_, pkt) = fcQueue.first()
                val need = 4 + pkt.size + Yaps.calcPadding(pkt.size)
                if (consumed + need > length) break
                consumed += need
                fcQueue.removeFirst()
            }
            refreshStatusRegs()
        }
        return out
    }

    /** A WRITE into the YDS window: chunks of a `[delimiter][packet]...` stream; parse what is complete. */
    private fun handleYds(offset: Int, data: ByteArray) {
        if (offset == 0) { ydsBuf = ByteArray(0); ydsParsed = 0 }
        ydsBuf = ydsBuf.copyOf(maxOf(ydsBuf.size, offset + data.size)).also { System.arraycopy(data, 0, it, offset, data.size) }
        while (ydsParsed + 4 <= ydsBuf.size) {
            val delim = MorseUsbCommand.getLe32(ydsBuf, ydsParsed)
            if (!Yaps.isValidDelimiter(delim)) {
                delimiterCrcFailures++
                refreshStatusRegs()
                return
            }
            val size = Yaps.delimPktSize(yapsTable.reservedPageSize, delim) // padded length of the packet that follows
            if (ydsParsed + 4 + size > ydsBuf.size) return // rest of this packet arrives in a later chunk
            val pkt = ydsBuf.copyOfRange(ydsParsed + 4, ydsParsed + 4 + size)
            ydsParsed += 4 + size
            onHostPacket(Yaps.delimPoolId(delim), pkt)
        }
    }

    private fun onHostPacket(queue: Int, pkt: ByteArray) {
        if (queue != Yaps.CMD_Q) { packetsReceived += queue to pkt; return }
        val hdr = SkbHeader.parse(pkt)
        if (hdr.sync != SkbHeader.SYNC || hdr.channel != SkbChan.COMMAND) { packetsReceived += queue to pkt; return }
        val c = pkt.copyOfRange(hdr.payloadOffset, hdr.payloadOffset + hdr.len)
        fun u16(o: Int) = (c[o].toInt() and 0xFF) or ((c[o + 1].toInt() and 0xFF) shl 8)
        val messageId = u16(2); val bodyLen = u16(4); val hostId = u16(6); val vifId = u16(8)
        val body = c.copyOfRange(Cmd.HEADER_SIZE, Cmd.HEADER_SIZE + bodyLen)
        commandsSeen += SeenCommand(messageId, hostId, vifId, body)
        if (dropNextCommands > 0) { dropNextCommands--; return }
        val (status, respBody) = when (messageId) {
            Cmd.GET_VERSION -> 0 to (le32(versionString.length) + versionString.toByteArray(Charsets.ISO_8859_1))
            Cmd.HEALTH_CHECK -> 0 to ByteArray(0)
            Cmd.ADD_INTERFACE -> { nextVif++; 0 to ByteArray(0) }
            Cmd.REMOVE_INTERFACE -> 0 to ByteArray(0)
            Cmd.SET_CHANNEL -> 0 to le32(txPowerQdbm) // power the firmware has now, in qdBm
            Cmd.SET_TXPOWER -> { // applies the request cut to the limit and says what it applied, in qdBm
                txPowerQdbm = minOf(MorseUsbCommand.getLe32(body, 0), maxTxPowerQdbm)
                0 to le32(txPowerQdbm)
            }
            Cmd.GET_CAPABILITIES -> 0 to capabilities.let { c ->
                c.flags.fold(ByteArray(0)) { a, w -> a + le32(w) } +
                    byteArrayOf(c.ampduMss.toByte(), c.beamformeeStsCapability.toByte(), c.numberSoundingDimensions.toByte(),
                        c.maximumAmpduLengthExponent.toByte(), c.mmssOffset.toByte())
            }
            else -> unknownCommandStatus to ByteArray(0)
        }
        // ADD_INTERFACE answers with the new vif id in the response header
        val respVif = if (messageId == Cmd.ADD_INTERFACE) nextVif else vifId
        queueResponse(CommandChannel.responseBytes(messageId, hostId, respVif, status, respBody))
    }

    /** Queue a command response/event for the host, exactly as the chip would (skb header, maybe checksum, IRQ). */
    fun queueResponse(cmdBytes: ByteArray) {
        var skb = SkbHeader(SkbHeader.SYNC, SkbChan.COMMAND, cmdBytes.size, 0, 0, ByteArray(32)).encode() + cmdBytes
        if (checksumEnabled) skb = SkbHeader.withChecksum(skb)
        if (corruptNextResponse) { corruptNextResponse = false; skb[SkbHeader.SIZE] = (skb[SkbHeader.SIZE].toInt() xor 0x55).toByte() }
        queueFromChip(Yaps.CMD_RESP_Q, skb)
    }

    /** Queue any skb for the host on [pool] (e.g. a received frame on RX_Q). */
    fun queueFromChip(pool: Int, skb: ByteArray) {
        fcQueue.addLast(pool to skb)
        refreshStatusRegs()
        raiseIrq(1 shl Yaps.IRQ_FC_PKT_WAITING)
    }

    private fun le32(v: Int) = ByteArray(4).also { MorseUsbCommand.putLe32(it, 0, v) }
}
