// SPDX-License-Identifier: GPL-2.0-or-later
//
// Board configuration file (BCF) section selection. Port of morse_bcf_load() — morse_driver tag
// mm8108-2.2.3, firmware.c:528-699 — with the fallback table at :411-463, copy_bcf_section() at :490,
// add_regdom_to_buffer() at :320 and add_fallback_regdoms_to_buffer() at :509.
//
// Only the *selection* happens here; the caller writes the result to the firmware's BCF address.
package com.openmanet.halow.core.chip

class BcfException(message: String) : Exception(message)

/** The bytes to write (config + chosen regdom, each padded to a word with 0xFF) and the regdom list. */
class BcfSelection(val bytes: ByteArray, val regdoms: List<String>, val usedFallback: String?)

/**
 * What a calibration file allows, read from its board config and the regulatory section of one country, so a file can
 * be checked before it is given to the radio.
 *
 * The format as far as it is understood (checked on the 14 files bundled with the app; not from a Morse document):
 *  - `.board_config` is a 16 byte header (magic 0xDEADBEEF little endian, then identifiers and the length) followed by
 *    TLVs {u8 tag, u8 length, value}. Tag 0x01 is the board's transmit power ceiling in quarter-dBm: 99 (24.75 dBm) in
 *    `bcf_mf15457.bin` and `bcf_boardtype_0807.bin`, 119 (29.75 dBm) in the high-power M20 module's file, 83 (20.75 dBm)
 *    in the older MF08651 file, 44 (11 dBm) in the 0x0802 board's.
 *  - `.regdom_<CC>` holds the country's rules as TLVs: tag 0xC9 a frequency in kHz (start, then end), 0xCA the bandwidth
 *    in MHz, 0xCB flags, and, where the rule backs the power off, 0xCC a cap in quarter-dBm (US, 4 and 8 MHz:
 *    21.5, 21.25, 20.0 and 19.25 dBm in the 24.75 dBm files).
 * The firmware applies the lower of the ceiling and the rule for the channel and then backs off further for the rate, so
 * these are upper bounds, not what a link will measure.
 */
class BcfInfo(
    /** The board's transmit power ceiling in dBm, or null if the board config has none. */
    val maxTxDbm: Double?,
    /** The caps of the chosen country's rules, each with the bandwidth of the rule it belongs to. */
    val ruleCaps: List<RuleCap>,
    /** The countries the file has a regulatory section for. */
    val countries: List<String>,
) {
    data class RuleCap(val bwMhz: Int, val dbm: Double)

    /**
     * The most the file lets a channel of [bwMhz] transmit, in dBm: the board's ceiling, lowered to the best cap of the
     * rules for that width if there are any (the channel may sit in a tighter sub-band).
     */
    fun upperBoundFor(bwMhz: Int): Double? {
        val ceiling = maxTxDbm ?: return null
        val caps = ruleCaps.filter { it.bwMhz == bwMhz }.map { it.dbm }
        return if (caps.isEmpty()) ceiling else minOf(ceiling, caps.max())
    }
}

class BcfImage private constructor(private val data: ByteArray, private val elf: ElfFile) {

    val size: Int get() = data.size
    val crc32: Long get() = FirmwareImage.crc32(data)

    /**
     * Reads what the file allows for [country] (falling back to the same country the radio would). Throws [BcfException] if
     * this is not a calibration file at all: no board config, or one without the magic.
     */
    fun describe(country: String): BcfInfo {
        val cfg = elf.sections.firstOrNull { it.name == ".board_config" } ?: throw BcfException("no .board_config section")
        val cfgBytes = sectionBytes(cfg)
        if (cfgBytes.size < 16 || cfgBytes[0] != 0xEF.toByte() || cfgBytes[1] != 0xBE.toByte() ||
            cfgBytes[2] != 0xAD.toByte() || cfgBytes[3] != 0xDE.toByte()
        ) throw BcfException("the board config does not start with the expected magic")
        var maxQ: Int? = null
        var i = 16
        while (i + 2 <= cfgBytes.size) {
            val tag = cfgBytes[i].toInt() and 0xFF
            val len = cfgBytes[i + 1].toInt() and 0xFF
            if (i + 2 + len > cfgBytes.size) break
            if (tag == 0x01 && len == 4 && maxQ == null) maxQ = le32(cfgBytes, i + 2)
            i += 2 + len
        }

        val countries = elf.sections.filter { it.name.startsWith(REG_PREFIX) }.map { it.name.substring(REG_PREFIX.length) }
        val cc = country.take(2).uppercase()
        val reg = elf.sections.firstOrNull { it.name == REG_PREFIX + cc }
            ?: countryFallback(cc)?.let { fb -> elf.sections.firstOrNull { it.name == REG_PREFIX + fb } }
        val caps = ArrayList<BcfInfo.RuleCap>()
        if (reg != null) {
            val b = sectionBytes(reg)
            var bw = 0
            var j = 0
            while (j + 2 <= b.size) {
                val tag = b[j].toInt() and 0xFF
                val len = b[j + 1].toInt() and 0xFF
                val known = (tag == 0xC9 && len == 4) || (tag == 0xCA && len == 1) || (tag == 0xCB && len == 4) || (tag == 0xCC && len == 2)
                if (!known || j + 2 + len > b.size) { j++; continue } // header bytes, padding: scan on
                if (tag == 0xCA) bw = b[j + 2].toInt() and 0xFF
                if (tag == 0xCC) caps += BcfInfo.RuleCap(bw, ((b[j + 2].toInt() and 0xFF) or ((b[j + 3].toInt() and 0xFF) shl 8)) / 4.0)
                j += 2 + len
            }
        }
        return BcfInfo(maxQ?.let { it / 4.0 }, caps, countries)
    }

    private fun sectionBytes(s: ElfFile.Section): ByteArray {
        if (s.offset > data.size || s.size > data.size - s.offset) throw BcfException("section ${s.name} outside file")
        return data.copyOfRange(s.offset.toInt(), (s.offset + s.size).toInt())
    }

    private fun le32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    /**
     * @param country two-letter code the driver is configured with (`mors->country`).
     * @param regdomSetByOtp OTP fixed the country (`MORSE_STATE_FLAG_REGDOM_SET_BY_OTP`, firmware.c:571).
     * @param bufLen firmware-advertised BCF buffer size (`.fw_info` TLV 3, default 2048), firmware.c:545.
     */
    fun select(country: String, regdomSetByOtp: Boolean, bufLen: Int): BcfSelection {
        if (bufLen <= 0) throw BcfException("invalid BCF buffer length $bufLen")
        val buf = ByteArray(bufLen)
        val regdoms = ArrayList<String>()
        val fillRegdomsFromBcf = !regdomSetByOtp
        if (regdomSetByOtp) addRegdom(regdoms, country) // firmware.c:571-579

        // 1. board config: first ".board_config" section; remember its index (scan resumes there).
        var i = 0
        var configLen = -1
        while (i < elf.sections.size) {
            val s = elf.sections[i]
            if (s.name == ".board_config") {
                configLen = copySection(s, buf, 0, bufLen)
                break
            }
            i++
        }
        if (configLen < 0) throw BcfException("board config section not found in BCF")

        // 2. regdom for the configured country. NB upstream continues from index `i`, i.e. only
        //    sections at or after .board_config are considered (firmware.c:605 `for (; i < ...`).
        var regdomLen = -1
        while (i < elf.sections.size) {
            val s = elf.sections[i]
            i++
            if (!s.name.startsWith(REG_PREFIX)) continue
            val cc = s.name.substring(REG_PREFIX.length)
            if (fillRegdomsFromBcf) {
                addRegdom(regdoms, cc)
                addFallbackRegdoms(regdoms, cc)
            }
            if (cc.take(2) == country.take(2) && regdomLen < 0) {
                regdomLen = copySection(s, buf, configLen, bufLen - configLen)
                if (!fillRegdomsFromBcf) break // "Do not break if parsing all regdoms to save to sysfs"
            }
        }

        // 3. fallback country (firmware.c:640-668)
        var usedFallback: String? = null
        if (regdomLen < 0) {
            val fb = countryFallback(country)
            if (fb != null) {
                for (s in elf.sections) {
                    if (!s.name.startsWith(REG_PREFIX)) continue
                    if (s.name.substring(REG_PREFIX.length).take(2) != fb) continue
                    regdomLen = copySection(s, buf, configLen, bufLen - configLen)
                    usedFallback = fb
                    if (fillRegdomsFromBcf) addRegdom(regdoms, country)
                    break
                }
            }
        }
        if (regdomLen < 0) throw BcfException("country code $country not found in BCF")
        if (configLen + regdomLen > bufLen) {
            throw BcfException("BCF sections exceed allocated buffer (${configLen + regdomLen} > $bufLen)")
        }
        return BcfSelection(buf.copyOf(configLen + regdomLen), regdoms, usedFallback)
    }

    /** copy_bcf_section() firmware.c:490: returns padded length, or throws (-EINVAL / -ENOMEM upstream). */
    private fun copySection(s: ElfFile.Section, dest: ByteArray, destOff: Int, maxLen: Int): Int {
        val padded = roundToWord(s.size.toInt())
        if (s.offset > data.size || s.size > data.size - s.offset) throw BcfException("section ${s.name} outside file (EINVAL)")
        if (padded > maxLen) throw BcfException("section ${s.name} needs $padded bytes, only $maxLen available (ENOMEM)")
        System.arraycopy(data, s.offset.toInt(), dest, destOff, s.size.toInt())
        for (k in s.size.toInt() until padded) dest[destOff + k] = 0xFF.toByte()
        return padded
    }

    private fun addRegdom(list: MutableList<String>, cc: String) {
        // strscpy(buf, cc, 3) must return exactly 2 (firmware.c:332-334)
        if (cc.length != 2) throw BcfException("regdom code '$cc' is not 2 characters (EINVAL)")
        if (list.size >= MAX_NUM_REGDOMS) throw BcfException("too many regdoms (ENOMEM)")
        list += cc
    }

    private fun addFallbackRegdoms(list: MutableList<String>, fallbackCc: String) {
        for ((country, fb) in FALLBACK) if (fallbackCc.take(2) == fb) addRegdom(list, country)
    }

    companion object {
        private const val REG_PREFIX = ".regdom_"
        const val MAX_NUM_REGDOMS = 80

        fun parse(data: ByteArray): BcfImage = BcfImage(data, ElfFile.parse(data))

        /** firmware.c:411-463 — order matters for [addFallbackRegdoms]. */
        private val FALLBACK: List<Pair<String, String>> = buildList {
            add("MX" to "US")
            add("AR" to "AU"); add("CL" to "AU"); add("CO" to "AU")
            for (c in listOf(
                "AD", "AL", "AT", "BA", "BE", "BG", "CH", "CY", "CZ", "DE", "DK", "EE", "ES", "FI", "FR", "GE",
                "GF", "GR", "HR", "HU", "IE", "IS", "IT", "KE", "LI", "LT", "LU", "LV", "MC", "MD", "ME", "MK",
                "MT", "NL", "NO", "PL", "PT", "RO", "RS", "SE", "SI", "SK", "SM", "TR", "UA", "UG", "VA",
            )) add(c to "EU")
        }

        /** morse_bcf_country_fallback() firmware.c:469. */
        fun countryFallback(country: String): String? = FALLBACK.firstOrNull { it.first == country.take(2) }?.second
    }
}
