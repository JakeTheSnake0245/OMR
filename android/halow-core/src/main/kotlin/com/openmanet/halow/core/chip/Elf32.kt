// SPDX-License-Identifier: GPL-2.0-or-later
//
// Minimal ELF32-LE reader. Port of get_file_header()/get_section_header() and the program-header
// walk in morse_firmware_load() — morse_driver tag mm8108-2.2.3, firmware.c:62-87, :148-165, :260-275.
//
// Difference from upstream: every offset/size is bounds-checked. Linux trusts the blob it got from
// /lib/firmware; we are handed arbitrary user-selected files.
package com.openmanet.halow.core.chip

class ElfException(message: String) : Exception(message)

class ElfFile private constructor(
    val data: ByteArray,
    val entry: Int,
    val programHeaders: List<ProgramHeader>,
    val sections: List<Section>,
) {
    data class ProgramHeader(
        val type: Int,
        val offset: Long,
        val paddr: Int,
        val fileSize: Long,
        val memSize: Long,
    )

    data class Section(
        val index: Int,
        val name: String,
        val type: Int,
        val flags: Int,
        val addr: Int,
        val offset: Long,
        val size: Long,
    ) {
        /** Section contents, or null if the header points outside the file. */
        fun bytesIn(file: ByteArray): ByteArray? {
            if (offset < 0 || size < 0 || offset > file.size || size > file.size - offset) return null
            return file.copyOfRange(offset.toInt(), (offset + size).toInt())
        }
    }

    fun section(name: String): Section? = sections.firstOrNull { it.name == name }

    companion object {
        const val PT_LOAD = 1

        fun parse(data: ByteArray): ElfFile {
            if (data.size < 52) throw ElfException("too small for an ELF header (${data.size} bytes)")
            // firmware.c:67-75: magic, ELFCLASS32, ELFDATA2LSB
            if (data[0] != 0x7F.toByte() || data[1] != 'E'.code.toByte() ||
                data[2] != 'L'.code.toByte() || data[3] != 'F'.code.toByte()
            ) throw ElfException("not an ELF file (bad magic)")
            if (data[4].toInt() != 1) throw ElfException("not ELFCLASS32")
            if (data[5].toInt() != 1) throw ElfException("not little-endian")

            val entry = u32(data, 24).toInt()
            val phoff = u32(data, 28)
            val shoff = u32(data, 32)
            val phentsize = u16(data, 42)
            val phnum = u16(data, 44)
            val shentsize = u16(data, 46)
            val shnum = u16(data, 48)
            val shstrndx = u16(data, 50)

            val phdrs = ArrayList<ProgramHeader>(phnum)
            if (phnum > 0) {
                if (phentsize < 32) throw ElfException("e_phentsize $phentsize < 32")
                for (i in 0 until phnum) {
                    val o = phoff + i.toLong() * phentsize
                    if (o < 0 || o + 32 > data.size) throw ElfException("program header $i outside file")
                    val b = o.toInt()
                    phdrs += ProgramHeader(
                        type = u32(data, b).toInt(),
                        offset = u32(data, b + 4),
                        paddr = u32(data, b + 12).toInt(),
                        fileSize = u32(data, b + 16),
                        memSize = u32(data, b + 20),
                    )
                }
            }

            // Section names live in the section at e_shstrndx (firmware.c:253 "missing string table").
            val raw = ArrayList<IntArray>(shnum)
            val rawOff = ArrayList<LongArray>(shnum)
            if (shnum > 0) {
                if (shentsize < 40) throw ElfException("e_shentsize $shentsize < 40")
                for (i in 0 until shnum) {
                    val o = shoff + i.toLong() * shentsize
                    if (o < 0 || o + 40 > data.size) throw ElfException("section header $i outside file")
                    val b = o.toInt()
                    raw += intArrayOf(u32(data, b).toInt(), u32(data, b + 4).toInt(), u32(data, b + 8).toInt(), u32(data, b + 12).toInt())
                    rawOff += longArrayOf(u32(data, b + 16), u32(data, b + 20))
                }
            }
            if (shstrndx >= shnum) throw ElfException("missing section string table (shstrndx=$shstrndx, shnum=$shnum)")
            val strOff = rawOff[shstrndx][0]
            val strSize = rawOff[shstrndx][1]
            if (strOff > data.size || strSize > data.size - strOff) throw ElfException("string table outside file")

            val sections = (0 until shnum).map { i ->
                val nameOff = raw[i][0].toLong() and 0xFFFFFFFFL
                ElfFile.Section(
                    index = i,
                    name = cString(data, strOff, strSize, nameOff),
                    type = raw[i][1],
                    flags = raw[i][2],
                    addr = raw[i][3],
                    offset = rawOff[i][0],
                    size = rawOff[i][1],
                )
            }
            return ElfFile(data, entry, phdrs, sections)
        }

        private fun cString(data: ByteArray, tabOff: Long, tabSize: Long, nameOff: Long): String {
            if (nameOff >= tabSize) return ""
            val start = (tabOff + nameOff).toInt()
            val limit = (tabOff + tabSize).toInt()
            var end = start
            while (end < limit && data[end] != 0.toByte()) end++
            return String(data, start, end - start, Charsets.ISO_8859_1)
        }

        private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

        internal fun u32(b: ByteArray, o: Int): Long =
            ((b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
                ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24))
    }
}
