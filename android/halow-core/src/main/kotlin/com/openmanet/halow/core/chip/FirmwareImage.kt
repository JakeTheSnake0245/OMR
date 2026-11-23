// SPDX-License-Identifier: GPL-2.0-or-later
//
// The parts of morse_firmware_load() / extract_firmware_info() that depend only on the file —
// morse_driver tag mm8108-2.2.3, firmware.c:89-137 (parse_firmware_info), :197-230, :232-318.
package com.openmanet.halow.core.chip

import com.openmanet.halow.core.usb.MorseUsbCommand

/** Round up to a whole 32-bit word: ROUND_BYTES_TO_WORD, misc.h:13. */
internal fun roundToWord(n: Int): Int = (n + 3) and 3.inv()

class FirmwareImage private constructor(
    val elf: ElfFile,
    val size: Int,
    /** `.fw_info` TLV 3, default [BCF_DEFAULT_SIZE] (firmware.c:95, :123-127). */
    val bcfSize: Int,
    /** `.fw_info` TLV 1; 0 if the firmware did not provide it. */
    val bcfAddress: Int,
    /** `sh_addr` of `.security_manifest`, if present (firmware.c:301-309). */
    val securityManifestAddr: Int?,
    val crc32: Long,
) {
    val entry: Int get() = elf.entry

    /** One chunk to `dm_write`, already padded to a whole word with 0xFF (firmware.c:286-292). */
    class Segment(val address: Int, val data: ByteArray) {
        override fun toString() = "segment @0x%08X +%d".format(address, data.size)
    }

    private lateinit var rawData: ByteArray

    /**
     * The PT_LOAD segments to write, in program-header order, applying upstream's exact filters:
     *  - skip p_paddr == IFLASH (0x400000) / DFLASH (0xC00000)            firmware.c:273-279
     *  - skip non-PT_LOAD or p_memsz == 0                                 firmware.c:281
     *  - write only if filesz && offset && (offset + filesz) < file.size  firmware.c:284-285
     *    (note the strict `<`: a segment ending exactly at EOF is skipped, as upstream does)
     */
    fun segments(): List<Segment> = elf.programHeaders.mapNotNull { p ->
        if (p.paddr == IFLASH_BASE_ADDR || p.paddr == DFLASH_BASE_ADDR) return@mapNotNull null
        if (p.type != ElfFile.PT_LOAD || p.memSize == 0L) return@mapNotNull null
        if (p.fileSize == 0L || p.offset == 0L || p.offset + p.fileSize >= rawData.size) return@mapNotNull null
        val filesz = p.fileSize.toInt()
        val padded = ByteArray(roundToWord(filesz)) { 0xFF.toByte() }
        System.arraycopy(rawData, p.offset.toInt(), padded, 0, filesz)
        Segment(p.paddr, padded)
    }

    companion object {
        const val IFLASH_BASE_ADDR = 0x400000
        const val DFLASH_BASE_ADDR = 0xC00000
        const val BCF_DEFAULT_SIZE = 2048
        private const val FW_INFO_TLV_BCF_ADDR = 1
        private const val FW_INFO_TLV_BCF_SIZE = 3

        fun parse(data: ByteArray): FirmwareImage {
            val elf = ElfFile.parse(data)
            var bcfSize = BCF_DEFAULT_SIZE
            var bcfAddr = 0

            // extract_firmware_info(): first section named exactly ".fw_info"
            elf.section(".fw_info")?.bytesIn(data)?.let { info ->
                var p = 0
                // firmware.c:98-136 — header is 4 bytes {u16 type, u16 length}
                while (p + 4 <= info.size) {
                    val type = u16(info, p)
                    val len = u16(info, p + 2)
                    if (p + 4 + len > info.size) break // "Malformed .fw_info TLV"
                    val v = p + 4
                    when (type) {
                        FW_INFO_TLV_BCF_ADDR -> if (len == 4) bcfAddr = MorseUsbCommand.getLe32(info, v)
                        FW_INFO_TLV_BCF_SIZE -> if (len == 4) {
                            val s = MorseUsbCommand.getLe32(info, v)
                            if (s != 0) bcfSize = s
                        }
                    }
                    p += 4 + len
                }
            }

            val manifest = elf.section(".security_manifest")?.addr
            val img = FirmwareImage(elf, data.size, bcfSize, bcfAddr, manifest, crc32(data))
            img.rawData = data
            return img
        }

        private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

        /** `binary_crc()` firmware.c:1361 — standard zlib/IEEE CRC-32, as printed by `crc32` on the command line. */
        fun crc32(data: ByteArray): Long = java.util.zip.CRC32().also { it.update(data) }.value
    }
}
