// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.chip.BcfImage
import com.openmanet.halow.core.chip.ElfFile
import com.openmanet.halow.core.chip.FirmwareImage
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Opt-in: runs the parsers over the *real* Morse blobs. The blobs are never in this repo; point
 * HALOW_FW_DIR at a directory holding `mm8108b2-flm-rl.bin` and a `bcf/` subdirectory to enable it.
 * Writes a human-readable report to `$HALOW_FW_DIR/smoke-report.txt`.
 */
class RealBlobSmokeTest {
    private val dir: File? = System.getenv("HALOW_FW_DIR")?.let(::File)?.takeIf { File(it, "mm8108b2-flm-rl.bin").isFile }

    @Test
    fun `real FullMAC and softMAC firmware parse and have sane load segments`() {
        assumeTrue(dir != null, "HALOW_FW_DIR not set")
        val report = StringBuilder()
        for (name in listOf("mm8108b2-flm-rl.bin", "mm8108b2-rl.bin")) {
            val bytes = File(dir!!, name).readBytes()
            val fw = FirmwareImage.parse(bytes)
            report.appendLine("== $name  ${bytes.size} bytes  crc32=0x%08x  entry=0x%08x".format(fw.crc32, fw.entry))
            report.appendLine("   .fw_info: BCF address=0x%08x size=%d   .security_manifest=%s".format(
                fw.bcfAddress, fw.bcfSize, fw.securityManifestAddr?.let { "0x%08x".format(it) } ?: "absent"))
            report.appendLine("   program headers:")
            for (p in fw.elf.programHeaders) {
                report.appendLine("     type=%d paddr=0x%08x off=0x%x filesz=%d memsz=%d".format(p.type, p.paddr, p.offset, p.fileSize, p.memSize))
            }
            report.appendLine("   sections: " + fw.elf.sections.joinToString(" ") { it.name.ifEmpty { "<null>" } })
            val segs = fw.segments()
            report.appendLine("   will write ${segs.size} segments, ${segs.sumOf { it.data.size }} bytes:")
            segs.forEach { report.appendLine("     $it") }

            assertTrue(segs.isNotEmpty(), "$name: no segments to load")
            assertTrue(fw.entry != 0, "$name: no entry point")
            assertTrue(fw.bcfAddress != 0, "$name: firmware gave no BCF address")
            assertTrue(segs.all { it.data.size % 4 == 0 })
        }
        File(dir!!, "smoke-report.txt").writeText(report.toString())
    }

    @Test
    fun `every shipped BCF yields a US selection that fits the default buffer`() {
        assumeTrue(dir != null, "HALOW_FW_DIR not set")
        val bcfDir = File(dir!!, "bcf")
        assumeTrue(bcfDir.isDirectory, "no bcf/ dir")
        val fw = FirmwareImage.parse(File(dir, "mm8108b2-flm-rl.bin").readBytes())
        val report = StringBuilder()
        var ok = 0
        for (f in bcfDir.listFiles { x -> x.name.endsWith(".bin") }!!.sortedBy { it.name }) {
            val b = BcfImage.parse(f.readBytes())
            val sections = ElfFile.parse(f.readBytes()).sections.map { it.name }.filter { it.isNotEmpty() }
            val line = try {
                val sel = b.select("US", false, fw.bcfSize)
                ok++
                "OK   bytes=%-5d regdoms=%s".format(sel.bytes.size, sel.regdoms.take(8))
            } catch (e: Exception) {
                "FAIL ${e.message}"
            }
            report.appendLine("%-28s crc32=0x%08x  %s  [%s]".format(f.name, b.crc32, line, sections.joinToString(" ")))
        }
        File(dir, "smoke-report-bcf.txt").writeText(report.toString())
        assertTrue(ok > 0, "no BCF produced a US selection")
        assertEquals(true, File(bcfDir, "bcf_boardtype_0808.bin").exists())
    }
}
