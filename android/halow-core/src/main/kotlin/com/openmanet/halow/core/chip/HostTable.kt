// SPDX-License-Identifier: GPL-2.0-or-later
//
// Host table + extended host table — morse_driver tag mm8108-2.2.3:
//   struct host_table                       hw.h:218-227
//   MORSE_FW_FLAGS_*                        hw.h:188-204
//   enum morse_cmd_boot_code                morse_commands.h:213-224
//   extended host table TLV layouts         firmware.h:36-160
//   morse_firmware_parse_extended_host_table firmware.c:1089-1190
//   MORSE_SEMVER_GET_*                      morse.h:62-64
package com.openmanet.halow.core.chip

import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.getLe32

object HostTable {
    /** MM81XX_REG_HOST_MAGIC_VALUE, mm81xx.c:18 */
    const val MAGIC = 0xDEADBEEF.toInt()

    // offsetof(struct host_table, …)
    const val OFF_MAGIC = 0
    const val OFF_FW_VERSION = 4
    const val OFF_HOST_FLAGS = 8
    const val OFF_FIRMWARE_FLAGS = 12
    const val OFF_MEMCMD_CMD_ADDR = 16
    const val OFF_MEMCMD_RESP_ADDR = 20
    const val OFF_EXT_HOST_TABLE_ADDR = 24

    /** MORSE_CMD_SEMVER_{MAJOR,MINOR,PATCH}, morse_commands.h:19-21 — the command ABI this port targets. */
    const val DRIVER_CMD_SEMVER_MAJOR = 57
    const val DRIVER_CMD_SEMVER_MINOR = 20
    const val DRIVER_CMD_SEMVER_PATCH = 0

    // MORSE_FW_FLAGS_* (hw.h:188-204)
    const val FW_FLAG_SUPPORT_S1G = 1 shl 0
    const val FW_FLAG_BUSY_ACTIVE_LOW = 1 shl 1
    const val FW_FLAG_REPORTS_TX_BEACON_COMPLETION = 1 shl 2
    const val FW_FLAG_SUPPORT_HW_SCAN = 1 shl 3
    const val FW_FLAG_SUPPORT_CHIP_HALT_IRQ = 1 shl 4
    const val FW_FLAG_TOGGLES_BUSY_PIN_ON_WAKE_PIN = 1 shl 8
    const val FW_FLAG_SUPPORT_HW_REATTACH = 1 shl 9
    const val FW_FLAG_SUPPORT_FULLMAC_REPORT = 1 shl 10
    const val FW_FLAG_FAILSAFE_MODE = 1 shl 11

    fun describeFlags(f: Int): String {
        val names = listOf(
            FW_FLAG_SUPPORT_S1G to "S1G", FW_FLAG_BUSY_ACTIVE_LOW to "BUSY_ACTIVE_LOW",
            FW_FLAG_REPORTS_TX_BEACON_COMPLETION to "TX_BEACON_COMPLETION", FW_FLAG_SUPPORT_HW_SCAN to "HW_SCAN",
            FW_FLAG_SUPPORT_CHIP_HALT_IRQ to "CHIP_HALT_IRQ", FW_FLAG_TOGGLES_BUSY_PIN_ON_WAKE_PIN to "BUSY_ON_WAKE",
            FW_FLAG_SUPPORT_HW_REATTACH to "HW_REATTACH", FW_FLAG_SUPPORT_FULLMAC_REPORT to "FULLMAC_REPORT",
            FW_FLAG_FAILSAFE_MODE to "FAILSAFE",
        )
        return names.filter { (bit, _) -> f and bit != 0 }.joinToString("|") { it.second }.ifEmpty { "none" }
    }

    data class SemVer(val major: Int, val minor: Int, val patch: Int) {
        override fun toString() = "$major.$minor.$patch"
    }

    /** morse.h:62-64 */
    fun semver(x: Int) = SemVer((x ushr 22) and 0x3FF, (x ushr 10) and 0xFFF, x and 0x3FF)

    /** morse_firmware_boot_code_to_str(), firmware.c:1061 */
    fun bootCodeToString(code: Int): String = when (code) {
        0 -> "Boot not started"
        1 -> "BCF init failed"
        2 -> "BCF not found"
        3 -> "Invalid BCF length"
        4 -> "Invalid BCF CRC"
        5 -> "BCF version not supported"
        6 -> "BCF regdom length invalid"
        7 -> "BCF regdom CRC invalid"
        8 -> "BCF parse fail"
        255 -> "Boot completed successfully"
        else -> "Unknown boot code"
    }

    const val BOOT_CODE_NONE = 0
    const val BOOT_CODE_COMPLETE = 255
}

/** Parsed `struct extended_host_table`. Fields not present in the table keep their defaults. */
class ExtendedHostTable(
    val length: Int,
    val macAddress: ByteArray,
    val capabilities: S1gCapabilities?,
    val bypassTxStatusAddr: Int?,
    val bypassCmdRespAddr: Int?,
    val insertSkbChecksum: Boolean?,
    /** Raw `struct morse_yaps_hw_table` (yaps_hw.h:16-44); decoded in P3. */
    val yapsTable: ByteArray?,
    val pktMemory: PktMemory?,
    val headlessCfgAddr: Int?,
    val maxApNumSta: Int?,
    /** MORSE_FW_HOST_TABLE_TAG_BOOT_CODE; null if the firmware didn't publish one. */
    val bootCode: Int?,
    val crashInfo: List<CrashInfoLocation>,
    val warnings: List<String>,
) {
    class S1gCapabilities(
        val flags: IntArray,
        val ampduMss: Int,
        val beamformeeStsCapability: Int,
        val numberSoundingDimensions: Int,
        /** Exponent: max A-MPDU length = 2^(13+exp) - 1 */
        val maximumAmpduLengthExponent: Int,
        val mmssOffset: Int,
    )

    class PktMemory(val baseAddr: Int, val pageLen: Int, val pageLenReserved: Int, val num: Int)
    class CrashInfoLocation(val addr: Int, val len: Int)

    val macString: String get() = macAddress.joinToString(":") { "%02x".format(it) }
    val macIsSet: Boolean get() = macAddress.any { it != 0.toByte() }

    companion object {
        // enum morse_fw_extended_host_table_tag, firmware.h:48-59
        private const val TAG_S1G_CAPABILITIES = 0
        private const val TAG_PAGER_BYPASS_TX_STATUS = 1
        private const val TAG_INSERT_SKB_CHECKSUM = 2
        private const val TAG_YAPS_TABLE = 3
        private const val TAG_PAGER_PKT_MEMORY = 4
        private const val TAG_PAGER_BYPASS_CMD_RESP = 5
        private const val TAG_HEADLESS_CFG_ADDR = 6
        private const val TAG_MAX_AP_NUM_STA = 7
        private const val TAG_BOOT_CODE = 8
        private const val TAG_CRASH_INFO_LOCATION = 9

        /** sizeof(struct extended_host_table) header: u32 length + u8 mac[6] (firmware.h:149-155). */
        const val HEADER_SIZE = 10

        /**
         * @param table the bytes read from `extended_host_table_addr`, rounded up to a whole word as
         *   firmware.c:882 does. The table's own length field bounds the TLV walk (firmware.c:1113).
         */
        fun parse(table: ByteArray): ExtendedHostTable {
            if (table.size < HEADER_SIZE) throw IllegalArgumentException("extended host table too short: ${table.size}")
            val length = getLe32(table, 0)
            val mac = table.copyOfRange(4, 10)
            val warnings = ArrayList<String>()
            // Upstream trusts `length`; we clamp to what we actually read.
            val end = if (length in HEADER_SIZE..table.size) length else table.size.also {
                if (length !in HEADER_SIZE..table.size) warnings += "table length $length outside read size ${table.size}; clamped"
            }

            var caps: S1gCapabilities? = null
            var txSts: Int? = null
            var cmdResp: Int? = null
            var csum: Boolean? = null
            var yaps: ByteArray? = null
            var pkt: PktMemory? = null
            var headless: Int? = null
            var maxSta: Int? = null
            var boot: Int? = null
            val crash = ArrayList<CrashInfoLocation>()

            var p = HEADER_SIZE
            while (p < end) {
                if (p + 4 > end) { warnings += "truncated TLV header at $p"; break }
                val tag = u16(table, p)
                val len = u16(table, p + 2)
                val body = p + 4
                // Each known TLV needs this many bytes in total (header included); skip malformed ones.
                fun need(n: Int): Boolean =
                    (len >= n && p + n <= end).also { if (!it) warnings += "TLV tag $tag at $p: length $len < required $n" }

                when (tag) {
                    TAG_S1G_CAPABILITIES -> if (need(25)) caps = S1gCapabilities(
                        flags = IntArray(4) { getLe32(table, body + 4 * it) },
                        ampduMss = u8(table, body + 16),
                        beamformeeStsCapability = u8(table, body + 17),
                        numberSoundingDimensions = u8(table, body + 18),
                        maximumAmpduLengthExponent = u8(table, body + 19),
                        mmssOffset = u8(table, body + 20),
                    )
                    TAG_PAGER_BYPASS_TX_STATUS -> if (need(8)) txSts = getLe32(table, body)
                    TAG_INSERT_SKB_CHECKSUM -> if (need(5)) csum = u8(table, body) != 0
                    TAG_YAPS_TABLE -> if (need(5)) yaps = table.copyOfRange(body, minOf(p + len, end))
                    TAG_PAGER_PKT_MEMORY -> if (need(12)) pkt = PktMemory(
                        baseAddr = getLe32(table, body),
                        pageLen = u16(table, body + 4),
                        pageLenReserved = u8(table, body + 6),
                        num = u8(table, body + 7),
                    )
                    TAG_PAGER_BYPASS_CMD_RESP -> if (need(8)) cmdResp = getLe32(table, body)
                    TAG_HEADLESS_CFG_ADDR -> if (need(8)) headless = getLe32(table, body)
                    TAG_MAX_AP_NUM_STA -> if (need(8)) maxSta = getLe32(table, body)
                    TAG_BOOT_CODE -> if (need(5)) boot = u8(table, body)
                    TAG_CRASH_INFO_LOCATION -> if (need(12)) crash += CrashInfoLocation(getLe32(table, body), getLe32(table, body + 4))
                    else -> Unit // unknown tags are skipped (firmware.c:1168)
                }

                if (len == 0) { // firmware.c:1173 "Found a 0 length TLV" — stop, don't spin
                    warnings += "zero-length TLV (tag $tag) at $p"
                    break
                }
                p += len
            }
            return ExtendedHostTable(length, mac, caps, txSts, cmdResp, csum, yaps, pkt, headless, maxSta, boot, crash, warnings)
        }

        private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
        private fun u16(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8)
    }
}
