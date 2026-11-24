// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.chip.BcfException
import com.openmanet.halow.core.chip.BcfImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a calibration file allows, read back from look-alikes built from bytes decoded out of the bundled files. */
class BcfInfoTest {
    // the start of bcf_boardtype_0807.bin's board config: header, then {0x00: 0x0f} {0x01: 99 qdBm} {0x04: ...}
    private fun boardConfig(maxQ: Int?) =
        hex("efbeadde" + "e01349a3" + "0d000100" + "48010000") +
            hex("0004" + "0f000000") +
            (if (maxQ != null) hex("0104") + TestElf.le32(maxQ) else ByteArray(0)) +
            hex("0404" + "07070707")

    // a US section shaped like the real one: header, a 1 MHz and a 2 MHz rule without a cap, 4 MHz and 8 MHz rules with caps
    private fun regdomUs() = hex(
        "67494193" + "70000000" + "555300" + "2e" +
            "c904" + "64c50d00" + "c904" + "0c270e00" + "ca01" + "01" + "cb04" + "01000000" +
            "c904" + "58c70d00" + "c904" + "18250e00" + "ca01" + "02" + "cb04" + "01000000" +
            "c904" + "30210e00" + "ca01" + "04" + "cc02" + "5600" +
            "c904" + "e0da0d00" + "ca01" + "08" + "cc02" + "5500" +
            "c904" + "20fa0d00" + "ca01" + "08" + "cc02" + "5000" +
            "c904" + "60190e00" + "ca01" + "08" + "cc02" + "4d00",
    )

    private fun bcf(maxQ: Int?, regdoms: List<Pair<String, ByteArray>> = listOf(".regdom_US" to regdomUs())) =
        BcfImage.parse(
            TestElf.build(
                0,
                secs = listOf(TestElf.Sec(".board_config", boardConfig(maxQ))) + regdoms.map { (n, d) -> TestElf.Sec(n, d) },
            ),
        )

    @Test
    fun `the ceiling and the per bandwidth caps are read as the real file's are`() {
        val info = bcf(99).describe("US")
        assertEquals(24.75, info.maxTxDbm)
        assertEquals(listOf(4 to 21.5, 8 to 21.25, 8 to 20.0, 8 to 19.25), info.ruleCaps.map { it.bwMhz to it.dbm })
        assertEquals(listOf("US"), info.countries)
    }

    @Test
    fun `the most a width may transmit is the ceiling lowered to the best cap for that width`() {
        val info = bcf(99).describe("US")
        assertEquals(24.75, info.upperBoundFor(1)) // no rule caps it
        assertEquals(24.75, info.upperBoundFor(2))
        assertEquals(21.5, info.upperBoundFor(4))
        assertEquals(21.25, info.upperBoundFor(8)) // the best of its sub-band caps
        assertEquals(29.75 - 0.0, bcf(119).describe("US").upperBoundFor(2))
    }

    @Test
    fun `a high power board's file reads higher than the dongle's`() {
        assertTrue(bcf(119).describe("US").maxTxDbm!! > bcf(99).describe("US").maxTxDbm!!)
        assertEquals(29.75, bcf(119).describe("US").maxTxDbm)
        assertEquals(11.0, bcf(44).describe("US").maxTxDbm)
    }

    @Test
    fun `a file with no ceiling says so instead of guessing`() {
        val info = bcf(null).describe("US")
        assertNull(info.maxTxDbm)
        assertNull(info.upperBoundFor(2))
    }

    @Test
    fun `a country without its own section uses the one the radio would`() {
        // MX falls back to US in the firmware's table
        val info = bcf(99).describe("MX")
        assertEquals(4, info.ruleCaps.size)
        // a country with no section and no fallback has no caps, but the ceiling is still there
        val none = bcf(99).describe("ZZ")
        assertEquals(emptyList(), none.ruleCaps)
        assertEquals(24.75, none.maxTxDbm)
    }

    @Test
    fun `something that is not a calibration file is refused`() {
        assertFailsWith<BcfException> {
            BcfImage.parse(TestElf.build(0, secs = listOf(TestElf.Sec(".other", ByteArray(8))))).describe("US")
        }
        assertFailsWith<BcfException> {
            BcfImage.parse(TestElf.build(0, secs = listOf(TestElf.Sec(".board_config", ByteArray(40))))).describe("US") // no magic
        }
        assertNotNull(bcf(99).describe("US"))
    }

    @Test
    fun `truncated or odd regulatory bytes never throw`() {
        for (cut in 0..regdomUs().size step 3) {
            bcf(99, listOf(".regdom_US" to regdomUs().copyOf(cut))).describe("US")
        }
    }
}
