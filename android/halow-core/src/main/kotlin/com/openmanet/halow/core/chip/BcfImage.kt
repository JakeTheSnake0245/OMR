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

class BcfImage private constructor(private val data: ByteArray, private val elf: ElfFile) {

    val size: Int get() = data.size
    val crc32: Long get() = FirmwareImage.crc32(data)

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
