// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.usb.MorseUsbCommand

/** Builds tiny ELF32-LE images for tests (firmware and BCF look-alikes). Not a general-purpose linker. */
object TestElf {
    class Seg(
        val paddr: Int,
        val data: ByteArray,
        val memSize: Int = data.size,
        val type: Int = 1, // PT_LOAD
    )

    class Sec(val name: String, val data: ByteArray, val addr: Int = 0)

    /** TLV for the `.fw_info` section: {u16 type, u16 length, value}. */
    fun tlv(type: Int, value: ByteArray): ByteArray =
        byteArrayOf(type.toByte(), (type shr 8).toByte(), value.size.toByte(), (value.size shr 8).toByte()) + value

    fun le32(v: Int) = ByteArray(4).also { MorseUsbCommand.putLe32(it, 0, v) }

    fun build(entry: Int, segs: List<Seg> = emptyList(), secs: List<Sec> = emptyList()): ByteArray {
        val phoff = 52
        var cursor = phoff + 32 * segs.size

        val segOffsets = segs.map { s -> cursor.also { cursor += align4(s.data.size) } }
        val secOffsets = secs.map { s -> cursor.also { cursor += align4(s.data.size) } }

        // section name table: "\0" + names
        val strtab = java.io.ByteArrayOutputStream().apply { write(0) }
        val nameOffs = secs.map { s -> strtab.size().also { strtab.write(s.name.toByteArray()); strtab.write(0) } }
        val shstrName = strtab.size().also { strtab.write(".shstrtab".toByteArray()); strtab.write(0) }
        val strBytes = strtab.toByteArray()
        val strOff = cursor.also { cursor += align4(strBytes.size) }
        val shoff = cursor
        val shnum = secs.size + 2 // null + secs + shstrtab
        cursor += 40 * shnum

        val out = ByteArray(cursor)
        // e_ident
        out[0] = 0x7F; out[1] = 'E'.code.toByte(); out[2] = 'L'.code.toByte(); out[3] = 'F'.code.toByte()
        out[4] = 1; out[5] = 1; out[6] = 1
        put16(out, 16, 2); put16(out, 18, 0xF3); put32(out, 20, 1)
        put32(out, 24, entry); put32(out, 28, if (segs.isEmpty()) 0 else phoff); put32(out, 32, shoff)
        put16(out, 40, 52); put16(out, 42, 32); put16(out, 44, segs.size)
        put16(out, 46, 40); put16(out, 48, shnum); put16(out, 50, shnum - 1)

        segs.forEachIndexed { i, s ->
            val o = phoff + 32 * i
            put32(out, o, s.type); put32(out, o + 4, segOffsets[i]); put32(out, o + 8, s.paddr); put32(out, o + 12, s.paddr)
            put32(out, o + 16, s.data.size); put32(out, o + 20, s.memSize); put32(out, o + 24, 7); put32(out, o + 28, 4)
            System.arraycopy(s.data, 0, out, segOffsets[i], s.data.size)
        }
        secs.forEachIndexed { i, s -> System.arraycopy(s.data, 0, out, secOffsets[i], s.data.size) }
        System.arraycopy(strBytes, 0, out, strOff, strBytes.size)

        fun sh(index: Int, name: Int, type: Int, addr: Int, off: Int, size: Int) {
            val o = shoff + 40 * index
            put32(out, o, name); put32(out, o + 4, type); put32(out, o + 12, addr); put32(out, o + 16, off); put32(out, o + 20, size)
        }
        sh(0, 0, 0, 0, 0, 0)
        secs.forEachIndexed { i, s -> sh(i + 1, nameOffs[i], 1, s.addr, secOffsets[i], s.data.size) }
        sh(shnum - 1, shstrName, 3, 0, strOff, strBytes.size)
        return out
    }

    /** Overwrite a 32-bit field of program header [index] (0=type,4=offset,12=paddr,16=filesz,20=memsz). */
    fun patchPhdr(elf: ByteArray, index: Int, field: Int, value: Int) = put32(elf, 52 + 32 * index + field, value)

    private fun align4(n: Int) = (n + 3) and 3.inv()
    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte() }
    private fun put32(b: ByteArray, o: Int, v: Int) = MorseUsbCommand.putLe32(b, o, v)

    // --- ready-made images -------------------------------------------------------------------

    /** A firmware-like ELF: two RAM segments, `.fw_info` (BCF @0x00200000, size 256), an iflash segment to be skipped. */
    fun firmware(
        entry: Int = 0x00100400,
        bcfAddr: Int = 0x00200000,
        bcfSize: Int = 256,
        manifest: Int? = null,
    ): ByteArray {
        val info = tlv(1, le32(bcfAddr)) + tlv(3, le32(bcfSize)) + tlv(99, byteArrayOf(1, 2, 3))
        val secs = buildList {
            add(Sec(".fw_info", info))
            if (manifest != null) add(Sec(".security_manifest", ByteArray(8) { 0x5A }, addr = manifest))
        }
        return build(
            entry,
            segs = listOf(
                Seg(0x00100000, ByteArray(1001) { (it % 251).toByte() }),            // 1001 B -> padded to 1004
                Seg(0x00120000, ByteArray(300) { 0x11 }, memSize = 1024),
                Seg(0x00400000, ByteArray(64) { 0x22 }),                              // IFLASH: skipped
                Seg(0x00130000, ByteArray(0), memSize = 0x100),                       // BSS-like: filesz 0, skipped
            ),
            secs = secs,
        )
    }

    /** A BCF-like ELF with `.board_config` followed by the given regdoms. */
    fun bcf(regdoms: List<String> = listOf("AU", "US", "EU"), configSize: Int = 70, regdomSize: Int = 33): ByteArray =
        build(
            0,
            secs = buildList {
                add(Sec(".board_config", ByteArray(configSize) { 0xC0.toByte() }))
                regdoms.forEachIndexed { i, cc -> add(Sec(".regdom_$cc", ByteArray(regdomSize) { (0x10 + i).toByte() })) }
            },
        )
}
