// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.chip.BcfException
import com.openmanet.halow.core.chip.BcfImage
import com.openmanet.halow.core.chip.ElfException
import com.openmanet.halow.core.chip.ElfFile
import com.openmanet.halow.core.chip.FirmwareImage
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** firmware.c:62-165 (ELF), :89-137 (.fw_info), :232-318 (load rules). */
class ElfAndFirmwareImageTest {

    @Test
    fun `elf parse finds sections by exact name`() {
        val elf = ElfFile.parse(TestElf.firmware())
        assertNotNull(elf.section(".fw_info"))
        assertNull(elf.section(".fw_inf"))
        assertNull(elf.section(".fw_info2"))
    }

    @Test
    fun `elf rejects garbage and truncated files`() {
        assertFailsWith<ElfException> { ElfFile.parse(ByteArray(10)) }
        assertFailsWith<ElfException> { ElfFile.parse(ByteArray(200)) }
        val good = TestElf.firmware()
        assertFailsWith<ElfException> { ElfFile.parse(good.copyOf(good.size - 20)) } // section headers cut off
        val notLe = good.copyOf().also { it[5] = 2 }
        assertFailsWith<ElfException> { ElfFile.parse(notLe) }
        val elf64 = good.copyOf().also { it[4] = 2 }
        assertFailsWith<ElfException> { ElfFile.parse(elf64) }
    }

    @Test
    fun `elf rejects out of range section string table index`() {
        val good = TestElf.firmware().copyOf()
        good[50] = 0x7F // e_shstrndx = 127
        assertFailsWith<ElfException> { ElfFile.parse(good) }
    }

    @Test
    fun `fw_info supplies bcf address and size and unknown TLVs are skipped`() {
        val fw = FirmwareImage.parse(TestElf.firmware(bcfAddr = 0x00212340, bcfSize = 4096))
        assertEquals(0x00212340, fw.bcfAddress)
        assertEquals(4096, fw.bcfSize)
    }

    @Test
    fun `missing fw_info defaults to size 2048 and address 0`() {
        val fw = FirmwareImage.parse(TestElf.build(0x1000, segs = listOf(TestElf.Seg(0x100000, ByteArray(8)))))
        assertEquals(FirmwareImage.BCF_DEFAULT_SIZE, fw.bcfSize)
        assertEquals(0, fw.bcfAddress)
    }

    @Test
    fun `zero bcf size TLV falls back to default`() {
        val info = TestElf.tlv(1, TestElf.le32(0x2000)) + TestElf.tlv(3, TestElf.le32(0))
        val fw = FirmwareImage.parse(TestElf.build(1, secs = listOf(TestElf.Sec(".fw_info", info))))
        assertEquals(FirmwareImage.BCF_DEFAULT_SIZE, fw.bcfSize)
        assertEquals(0x2000, fw.bcfAddress)
    }

    @Test
    fun `malformed fw_info TLV stops parsing but keeps what was read`() {
        val bad = byteArrayOf(3, 0, 0x40, 0, 1, 2) // type 3, claims 64 bytes, only 2 present
        val info = TestElf.tlv(1, TestElf.le32(0x3000)) + bad
        val fw = FirmwareImage.parse(TestElf.build(1, secs = listOf(TestElf.Sec(".fw_info", info))))
        assertEquals(0x3000, fw.bcfAddress)
        assertEquals(FirmwareImage.BCF_DEFAULT_SIZE, fw.bcfSize)
    }

    @Test
    fun `segments skip iflash dflash bss and zero-length and pad to a word with 0xFF`() {
        val fw = FirmwareImage.parse(TestElf.firmware())
        val segs = fw.segments()
        assertEquals(listOf(0x00100000, 0x00120000), segs.map { it.address })

        val s0 = segs[0].data
        assertEquals(1004, s0.size)                       // 1001 -> next multiple of 4
        assertContentEquals(ByteArray(1001) { (it % 251).toByte() }, s0.copyOf(1001))
        assertContentEquals(ByteArray(3) { 0xFF.toByte() }, s0.copyOfRange(1001, 1004))

        assertEquals(300, segs[1].data.size)              // already a word multiple
        assertTrue(segs[1].data.all { it == 0x11.toByte() })
    }

    @Test
    fun `dflash segment is skipped too`() {
        val elf = TestElf.build(1, segs = listOf(TestElf.Seg(0xC00000, ByteArray(16)), TestElf.Seg(0x1000, ByteArray(16))))
        assertEquals(listOf(0x1000), FirmwareImage.parse(elf).segments().map { it.address })
    }

    @Test
    fun `non LOAD segments are skipped`() {
        val elf = TestElf.build(1, segs = listOf(TestElf.Seg(0x1000, ByteArray(16), type = 4), TestElf.Seg(0x2000, ByteArray(16))))
        assertEquals(listOf(0x2000), FirmwareImage.parse(elf).segments().map { it.address })
    }

    @Test
    fun `a segment ending exactly at EOF is skipped because upstream uses strict less-than`() {
        val elf = TestElf.build(1, segs = listOf(TestElf.Seg(0x1000, ByteArray(16)), TestElf.Seg(0x2000, ByteArray(16))))
        // stretch segment 1 so offset+filesz == file size
        val off = ElfFile.parse(elf).programHeaders[1].offset.toInt()
        TestElf.patchPhdr(elf, 1, 16, elf.size - off)
        assertEquals(listOf(0x1000), FirmwareImage.parse(elf).segments().map { it.address })
    }

    @Test
    fun `segment pointing outside the file is skipped not crashed`() {
        val elf = TestElf.build(1, segs = listOf(TestElf.Seg(0x1000, ByteArray(16))))
        TestElf.patchPhdr(elf, 0, 16, 0x7FFFFFF0)
        assertTrue(FirmwareImage.parse(elf).segments().isEmpty())
    }

    @Test
    fun `security manifest address and entry are exposed`() {
        val fw = FirmwareImage.parse(TestElf.firmware(entry = 0x00100400, manifest = 0x00118000))
        assertEquals(0x00118000, fw.securityManifestAddr)
        assertEquals(0x00100400, fw.entry)
        assertNull(FirmwareImage.parse(TestElf.firmware()).securityManifestAddr)
    }

    @Test
    fun `crc32 matches the zlib value`() {
        // crc32("123456789") = 0xCBF43926
        assertEquals(0xCBF43926L, FirmwareImage.crc32("123456789".toByteArray()))
    }
}

/** firmware.c:405-699 */
class BcfImageTest {

    private fun sel(bcf: ByteArray, cc: String = "US", otp: Boolean = false, buf: Int = 2048) =
        BcfImage.parse(bcf).select(cc, otp, buf)

    @Test
    fun `selects board config then the requested regdom, each padded to a word`() {
        val r = sel(TestElf.bcf(configSize = 70, regdomSize = 33))
        // 70 -> 72, 33 -> 36
        assertEquals(72 + 36, r.bytes.size)
        assertTrue(r.bytes.copyOfRange(0, 70).all { it == 0xC0.toByte() })
        assertTrue(r.bytes.copyOfRange(70, 72).all { it == 0xFF.toByte() })
        assertTrue(r.bytes.copyOfRange(72, 72 + 33).all { it == 0x11.toByte() }) // US is regdom index 1 -> 0x11
        assertTrue(r.bytes.copyOfRange(72 + 33, 108).all { it == 0xFF.toByte() })
        assertNull(r.usedFallback)
    }

    @Test
    fun `regdom list is every regdom plus fallback countries`() {
        val r = sel(TestElf.bcf(listOf("AU", "US", "EU")))
        assertTrue("AU" in r.regdoms && "US" in r.regdoms && "EU" in r.regdoms)
        assertTrue("MX" in r.regdoms)                       // fallback of US
        assertTrue("DE" in r.regdoms && "FR" in r.regdoms)  // fallbacks of EU
        assertTrue("AR" in r.regdoms)                       // fallback of AU
    }

    @Test
    fun `unknown country uses its fallback regdom`() {
        val r = sel(TestElf.bcf(listOf("AU", "US", "EU")), cc = "MX")
        assertEquals("US", r.usedFallback)
        assertTrue(r.bytes.copyOfRange(72, 72 + 33).all { it == 0x11.toByte() })
        assertTrue("MX" in r.regdoms)
    }

    @Test
    fun `country with no regdom and no fallback fails`() {
        assertFailsWith<BcfException> { sel(TestElf.bcf(listOf("AU", "US")), cc = "JP") }
    }

    @Test
    fun `regdom sections before board_config are ignored like upstream`() {
        val elf = TestElf.build(
            0,
            secs = listOf(
                TestElf.Sec(".regdom_US", ByteArray(8) { 1 }),
                TestElf.Sec(".board_config", ByteArray(8) { 2 }),
            ),
        )
        assertFailsWith<BcfException> { sel(elf, cc = "US") }
    }

    @Test
    fun `missing board config fails`() {
        assertFailsWith<BcfException> { sel(TestElf.build(0, secs = listOf(TestElf.Sec(".regdom_US", ByteArray(8))))) }
    }

    @Test
    fun `sections that do not fit the firmware buffer fail`() {
        assertFailsWith<BcfException> { sel(TestElf.bcf(configSize = 100, regdomSize = 100), buf = 150) }
        assertFailsWith<BcfException> { sel(TestElf.bcf(configSize = 200), buf = 100) }
    }

    @Test
    fun `OTP-fixed country is used and only that regdom is searched`() {
        val r = sel(TestElf.bcf(listOf("AU", "US", "EU")), cc = "AU", otp = true)
        assertEquals(listOf("AU"), r.regdoms)
        assertTrue(r.bytes.copyOfRange(72, 72 + 33).all { it == 0x10.toByte() })
    }

    @Test
    fun `three letter regdom names are rejected when collecting regdoms`() {
        assertFailsWith<BcfException> { sel(TestElf.bcf(listOf("US", "USA"))) }
    }
}
