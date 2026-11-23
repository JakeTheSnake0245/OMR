// SPDX-License-Identifier: GPL-2.0-or-later
//
// Port of mm81xx_get_fw_path() and helpers — morse_driver tag mm8108-2.2.3:
//   mm81xx.c:481-495  mm81xx_get_revision_string
//   mm81xx.c:497-509  mm81xx_get_fw_variant_string
//   mm81xx.c:511-536  mm81xx_get_fw_path
//   firmware.h:17-21  MORSE_FW_DIR / MORSE_FW_*_STRING / MORSE_FW_EXT
//   hw.h:180-182      FW_RAM_ONLY_STRING / FW_ROM_LINKED_STRING("-rl") / FW_ROM_ALL_STRING
//
// P0 only *displays* the expected filename; loading is P1.
package com.openmanet.halow.core.chip

enum class FirmwareVariant(val suffix: String) {
    /** default softMAC (no variant string) */
    SOFTMAC(""),

    /** MORSE_FW_FULLMAC_STRING — STA + monitor only, per wiphy.c */
    FULLMAC("-flm"),

    /** MORSE_FW_THIN_LMAC_STRING */
    THIN_LMAC("-tlm"),

    /** MORSE_FW_VIRTUAL_STA_STRING — test mode */
    VIRTUAL_STA("-vst"),
}

object FirmwareNames {
    const val DIR = "morse"
    const val EXT = ".bin"

    /** hw.h:181 — the upstream build links against ROM; this is baked into every filename. */
    const val ROM_LINKED = "-rl"

    /** mm81xx.c:114 */
    private const val MM8108_FW_BASE = "mm8108"

    /** mm81xx.c:481-495; "??" for an unknown revision exactly as upstream. */
    fun revisionString(chipId: Int): String = when ((chipId shr 8) and 0xF) {
        Mm81xx.MM8108B0_REV -> "b0"
        Mm81xx.MM8108B1_REV -> "b1"
        Mm81xx.MM8108B2_REV -> "b2"
        else -> "??"
    }

    /** mm81xx.c:511-536 */
    fun path(chipId: Int, variant: FirmwareVariant): String {
        val base = when ((chipId shr 8) and 0xF) {
            Mm81xx.MM8108B0_REV, Mm81xx.MM8108B1_REV, Mm81xx.MM8108B2_REV -> MM8108_FW_BASE
            else -> "mm81xx"
        }
        return "$DIR/$base${revisionString(chipId)}${variant.suffix}$ROM_LINKED$EXT"
    }
}
