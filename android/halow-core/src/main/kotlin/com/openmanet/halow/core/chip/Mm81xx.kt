// SPDX-License-Identifier: GPL-2.0-or-later
//
// Port of the MM81xx chip-ID decode — morse_driver tag mm8108-2.2.3:
//   morse.h:105-118   MORSE_DEVICE_ID / MORSE_DEVICE_GET_CHIP_{ID,REV,TYPE}
//   hw.h:143-175      CHIP_TYPE_*, MM81XX_ID, MM8108B{0,1,2}_REV, *_ID, *_FPGA_ID
//   mm81xx.c:22       MM81XX_REG_CHIP_ID (0x00002d20, "fixed location for a family of chipset")
//   mm81xx.c:861-869  mm81xx_chip_id_matches
//   mm81xx.c:462-479  mm81xx_get_hw_version
//   hw.c:438-460      morse_chip_cfg_set_and_validate
package com.openmanet.halow.core.chip

import com.openmanet.halow.core.usb.MorseBus

/** What the 32-bit value at [Mm81xx.REG_CHIP_ID] means. All rules are exact-equality like C. */
data class DecodedChipId(
    val raw: Int,
    /** MORSE_DEVICE_GET_CHIP_ID: bits 7:0 */
    val family: Int,
    /** MORSE_DEVICE_GET_CHIP_REV: bits 11:8 */
    val rev: Int,
    /** MORSE_DEVICE_GET_CHIP_TYPE: bits 15:12 */
    val type: Int,
    /** mm81xx_chip_id_matches(): the only six values the pinned driver accepts. */
    val accepted: Boolean,
    /** mm81xx_get_hw_version(): "MM8108B2", "MM8108B2-FPGA", ... or "unknown". */
    val hwVersion: String,
) {
    val isFpga: Boolean get() = type == Mm81xx.CHIP_TYPE_FPGA

    fun describe(): String = buildString {
        append("0x%08X".format(raw))
        append(" -> family=0x%X rev=0x%X type=0x%X".format(family, rev, type))
        append(" => ").append(hwVersion)
        if (!accepted) {
            append(" (REJECTED by morse_driver mm8108-2.2.3 mm81xx_chip_id_matches)")
        }
    }
}

object Mm81xx {
    /** mm81xx.c:22 */
    const val REG_CHIP_ID = 0x00002d20

    /** hw.h:143-144 */
    const val CHIP_TYPE_SILICON = 0x0
    const val CHIP_TYPE_FPGA = 0x1

    /** hw.h:154 MM81XX_ID */
    const val FAMILY_ID = 0x9

    /** hw.h:157-159 */
    const val MM8108B0_REV = 0x6
    const val MM8108B1_REV = 0x7
    const val MM8108B2_REV = 0x8

    /** morse.h:106-107 MORSE_DEVICE_ID(chip_id, chip_rev, chip_type) */
    fun deviceId(family: Int, rev: Int, type: Int): Int = family or (rev shl 8) or (type shl 12)

    /** hw.h:168-170 */
    val MM8108B0_ID = deviceId(FAMILY_ID, MM8108B0_REV, CHIP_TYPE_SILICON) // 0x0609
    val MM8108B1_ID = deviceId(FAMILY_ID, MM8108B1_REV, CHIP_TYPE_SILICON) // 0x0709
    val MM8108B2_ID = deviceId(FAMILY_ID, MM8108B2_REV, CHIP_TYPE_SILICON) // 0x0809

    /** hw.h:173-175 */
    val MM8108B0_FPGA_ID = deviceId(FAMILY_ID, MM8108B0_REV, CHIP_TYPE_FPGA) // 0x1609
    val MM8108B1_FPGA_ID = deviceId(FAMILY_ID, MM8108B1_REV, CHIP_TYPE_FPGA) // 0x1709
    val MM8108B2_FPGA_ID = deviceId(FAMILY_ID, MM8108B2_REV, CHIP_TYPE_FPGA) // 0x1809

    /** mm81xx.c:861 mm81xx_chip_id_matches */
    fun chipIdMatches(chipId: Int): Boolean =
        chipId == MM8108B0_ID || chipId == MM8108B1_ID || chipId == MM8108B2_ID ||
            chipId == MM8108B0_FPGA_ID || chipId == MM8108B1_FPGA_ID || chipId == MM8108B2_FPGA_ID

    /** mm81xx.c:462 mm81xx_get_hw_version */
    fun hwVersion(chipId: Int): String = when (chipId) {
        MM8108B0_FPGA_ID -> "MM8108B0-FPGA"
        MM8108B0_ID -> "MM8108B0"
        MM8108B1_FPGA_ID -> "MM8108B1-FPGA"
        MM8108B1_ID -> "MM8108B1"
        MM8108B2_FPGA_ID -> "MM8108B2-FPGA"
        MM8108B2_ID -> "MM8108B2"
        else -> "unknown"
    }

    fun decode(raw: Int): DecodedChipId = DecodedChipId(
        raw = raw,
        family = raw and 0xFF,
        rev = (raw shr 8) and 0xF,
        type = (raw shr 12) and 0xF,
        accepted = chipIdMatches(raw),
        hwVersion = hwVersion(raw),
    )

    /** hw.c:447 — `morse_reg32_read(mors, MORSE_REG_CHIP_ID(mors), &chip_id)`. */
    fun readChipId(bus: MorseBus): DecodedChipId = decode(bus.reg32Read(REG_CHIP_ID))
}
