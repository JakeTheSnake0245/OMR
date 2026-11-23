// SPDX-License-Identifier: GPL-2.0-or-later
//
// Chip capabilities and the S1G Capabilities element built from them.
//   enum morse_caps_flags / struct morse_caps / MORSE_CAPAB_SUPPORTED   capabilities.h
//   morse_cmd_get_capabilities                                          command.c (GET_CAPABILITIES, id 0x0025)
//   struct morse_cmd_mm_capabilities / _resp_get_capabilities           morse_commands.h:929-966
//   morse_mac_set_s1g_capab                                             mac.c:1215
//   morse_mac_update_custom_s1g_capab                                   mac.c (clears bits the driver config disables)
//   S1G_CAP* masks                                                      s1g_ies.h; layout per IEEE 802.11-2020 §9.4.2.199
// morse_driver tag mm8108-2.2.3.
package com.openmanet.halow.core.s1g

import com.openmanet.halow.core.hostif.Cmd
import com.openmanet.halow.core.hostif.CommandChannel
import com.openmanet.halow.core.usb.MorseUsbCommand.Companion.getLe32

/** enum morse_caps_flags: bit positions in the firmware capability words (capabilities.h). */
enum class Cap(val bit: Int) {
    MHZ_2(0), MHZ_4(1), MHZ_8(2), MHZ_16(3), SGI(4), S1G_LONG(5),
    TRAVELING_PILOT_ONE_STREAM(6), TRAVELING_PILOT_TWO_STREAM(7), MU_BEAMFORMEE(8), MU_BEAMFORMER(9),
    RD_RESPONDER(10), STA_TYPE_SENSOR(11), STA_TYPE_NON_SENSOR(12), GROUP_AID(13), NON_TIM(14), TIM_ADE(15),
    BAT(16), DYNAMIC_AID(17), UPLINK_SYNC(18), FLOW_CONTROL(19), AMPDU(20), AMSDU(21),
    CONTROL_RESPONSE_PREAMBLE_1MHZ(22), PAGE_SLICING(23), RAW(24), MCS8(25), MCS9(26), ASYMMETRIC_BA_SUPPORT(27),
    DAC(28), CAC(29), TXOP_SHARING_IMPLICIT_ACK(30), NDP_PSPOLL(31), FRAGMENT_BA(32), OBSS_MITIGATION(33),
    TMP_PS_MODE_SWITCH(34), SECTOR_TRAINING(35), UNSOLICIT_DYNAMIC_AID(36), NDP_BEAMFORMING_REPORT(37),
    MCS_NEGOTIATION(38), DUPLICATE_1MHZ(39), TACK_AS_PSPOLL(40), PV1(41), TWT_RESPONDER(42), TWT_REQUESTER(43),
    BDT(44), TWT_GROUPING(45), LINK_ADAPTATION_WO_NDP_CMAC(46), LONG_MPDU(47), TXOP_SECTORIZATION(48),
    GROUP_SECTORIZATION(49), HTC_VHT(50), HTC_VHT_MFB(51), HTC_VHT_MRQ(52), SS_2(53), SS_3(54), SS_4(55),
    SU_BEAMFORMEE(56), SU_BEAMFORMER(57), RX_STBC(58), TX_STBC(59), RX_LDPC(60), HW_FRAGMENT(61),
}

/** struct morse_caps: four 32-bit flag words plus the A-MPDU / beamforming parameters. */
class ChipCapabilities(
    val flags: IntArray = IntArray(WORDS),
    val ampduMss: Int = 0,
    val beamformeeStsCapability: Int = 0,
    val numberSoundingDimensions: Int = 0,
    val maximumAmpduLengthExponent: Int = 0,
    val mmssOffset: Int = 0,
) {
    init { require(flags.size == WORDS) }

    fun supports(c: Cap) = flags[c.bit / 32] ushr (c.bit % 32) and 1 != 0

    override fun toString() = "caps ${Cap.entries.filter { supports(it) }.joinToString(",")} " +
        "ampduMss=$ampduMss maxAmpduExp=$maximumAmpduLengthExponent"

    companion object {
        const val WORDS = 4

        fun of(vararg caps: Cap, ampduMss: Int = 0, maxAmpduExp: Int = 0): ChipCapabilities {
            val f = IntArray(WORDS)
            for (c in caps) f[c.bit / 32] = f[c.bit / 32] or (1 shl (c.bit % 32))
            return ChipCapabilities(f, ampduMss, 0, 0, maxAmpduExp, 0)
        }

        /** GET_CAPABILITIES response body after the status word: flags[4], 4 parameter bytes, mmss offset. */
        fun parse(body: ByteArray): ChipCapabilities {
            require(body.size >= 21) { "GET_CAPABILITIES response too short (${body.size} bytes)" }
            return ChipCapabilities(
                IntArray(WORDS) { getLe32(body, it * 4) },
                ampduMss = body[16].toInt() and 0xFF,
                beamformeeStsCapability = body[17].toInt() and 0xFF,
                numberSoundingDimensions = body[18].toInt() and 0xFF,
                maximumAmpduLengthExponent = body[19].toInt() and 0xFF,
                mmssOffset = body[20].toInt() and 0xFF,
            )
        }
    }
}

/** GET_CAPABILITIES (morse_cmd_get_capabilities). */
fun CommandChannel.getCapabilities(vifId: Int = 0): ChipCapabilities =
    ChipCapabilities.parse(call(Cmd.GET_CAPABILITIES, vifId = vifId).requireOk("GET_CAPABILITIES").body)

/** The S1G STA type the interface is configured as when the chip supports both (module parameter `sta_type`). */
enum class S1gStaType { SENSOR, NON_SENSOR }

/** The driver options that mask capability bits (mac.c module parameters; defaults as in the driver). */
class S1gCapabilityOptions(
    val enableSgiRc: Boolean = true,
    val enableTravPilot: Boolean = true,
    val enableAmpdu: Boolean = true,
    val cacEnabled: Boolean = false,
    val staType: S1gStaType = S1gStaType.NON_SENSOR,
)

object S1gCapabilities {
    /** Length of the element body: 10 capability octets + 5 supported-MCS/NSS octets. */
    const val SIZE = 15

    // S1G Capabilities Information masks (s1g_ies.h)
    private const val C0_S1G_LONG = 1 shl 0
    private const val C0_SGI_1 = 1 shl 1
    private const val C0_SGI_2 = 1 shl 2
    private const val C0_SGI_4 = 1 shl 3
    private const val C0_SGI_8 = 1 shl 4
    private const val C0_SGI_16 = 1 shl 5
    private const val C0_SGI_ALL = C0_SGI_1 or C0_SGI_2 or C0_SGI_4 or C0_SGI_8 or C0_SGI_16
    private const val C0_SUPP_4 = 1 shl 6
    private const val C0_SUPP_8 = 2 shl 6
    private const val C0_SUPP_16 = 3 shl 6
    private const val C2_MU_BFEE = 1 shl 4
    private const val C2_MU_BFER = 1 shl 3
    private const val C2_TRAV_MASK = 3 shl 6
    private const val C2_TRAV_1NSS = 1 shl 6
    private const val C2_TRAV_1_2NSS = 3 shl 6
    private const val C3_RD_RESPONDER = 1 shl 0
    private const val C3_MPDU_3895 = 0 // S1G_CAP3_SET_MPDU_MAX_LEN(0)
    private const val C3_AMPDU_EXP_SHIFT = 3
    private const val C3_AMPDU_EXP_MASK = 3 shl 3
    private const val C3_MIN_START_SHIFT = 5
    private const val C3_MIN_START_MASK = 7 shl 5
    private const val C3_MAX_MPDU_LEN_MASK = 1 shl 2
    private const val C4_UPLINK_SYNC = 1 shl 0
    private const val C4_DYNAMIC_AID = 1 shl 1
    private const val C4_BAT = 1 shl 2
    private const val C4_TIME_ADE = 1 shl 3
    private const val C4_NON_TIM = 1 shl 4
    private const val C4_GROUP_AID = 1 shl 5
    private const val C4_STA_TYPE_MASK = 3 shl 6
    private const val C4_STA_SENSOR = 1 shl 6
    private const val C4_STA_NON_SENSOR = 2 shl 6
    private const val C5_CAC = 1 shl 0
    private const val C5_DAC = 1 shl 1
    private const val C5_AMSDU = 1 shl 2
    private const val C5_AMPDU = 1 shl 3
    private const val C5_ASYMMETRIC_BA = 1 shl 4
    private const val C5_FLOW_CONTROL = 1 shl 5
    private const val C6_OBSS = 1 shl 0
    private const val C6_FRAGMENT_BA = 1 shl 1
    private const val C6_NDP_PS_POLL = 1 shl 2
    private const val C6_RAW = 1 shl 3
    private const val C6_TXOP_SHARING_IMP_ACK = 1 shl 5
    private const val C6_VHT_LINK_ADAPT = 3 shl 6
    private const val C7_TACK_AS_PS_POLL = 1 shl 0
    private const val C7_DUP_1MHZ = 1 shl 1
    private const val C7_1MHZ_CTL_RESPONSE_PREAMBLE = 1 shl 3
    private const val C7_NDP_BFING_REPORT_POLL = 1 shl 4
    private const val C7_UNSOLICITED_DYN_AID = 1 shl 5
    private const val C7_SECTOR_TRAINING = 1 shl 6
    private const val C7_TEMP_PS_MODE_SWITCH = 1 shl 7
    private const val C8_BDT = 1 shl 1
    private const val C8_TWT_REQUEST = 1 shl 5
    private const val C8_TWT_RESPOND = 1 shl 6
    private const val C8_PV1 = 1 shl 7
    private const val C9_LINK_ADAPT_PER_CONTROL_RESPONSE = 1 shl 0

    /** VHT-style 2-bit MCS map entries used by the Supported S1G-MCS and NSS Set: 0-8 = 1, 0-9 = 2, none = 3. */
    private const val MCS_0_8 = 1
    private const val MCS_0_9 = 2
    private const val MCS_NONE = 3

    /**
     * morse_mac_set_s1g_capab for a mesh point, then morse_mac_update_custom_s1g_capab with [options].
     * The result is the 15-byte element body.
     */
    fun build(caps: ChipCapabilities, options: S1gCapabilityOptions = S1gCapabilityOptions()): ByteArray {
        val c = IntArray(10)
        fun has(x: Cap) = caps.supports(x)

        // octet 0
        if (has(Cap.S1G_LONG)) c[0] = c[0] or C0_S1G_LONG
        c[0] = c[0] or C0_SGI_1
        if (has(Cap.MHZ_2)) c[0] = c[0] or C0_SGI_2
        if (has(Cap.MHZ_4)) c[0] = c[0] or C0_SGI_4
        if (has(Cap.MHZ_8)) c[0] = c[0] or C0_SGI_8
        if (has(Cap.MHZ_16)) c[0] = c[0] or C0_SGI_16
        // SW-3993 in the driver: always signal 4 MHz SGI, whatever the width support
        c[0] = c[0] or C0_SGI_4
        c[0] = c[0] or when {
            has(Cap.MHZ_16) -> C0_SUPP_16
            has(Cap.MHZ_8) -> C0_SUPP_8
            has(Cap.MHZ_4) -> C0_SUPP_4
            else -> 0
        }
        // octet 2
        if (has(Cap.MU_BEAMFORMEE)) c[2] = c[2] or C2_MU_BFEE
        if (has(Cap.MU_BEAMFORMER)) c[2] = c[2] or C2_MU_BFER
        if (has(Cap.TRAVELING_PILOT_ONE_STREAM)) c[2] = c[2] or C2_TRAV_1NSS
        else if (has(Cap.TRAVELING_PILOT_TWO_STREAM)) c[2] = c[2] or C2_TRAV_1_2NSS
        // octet 3
        if (has(Cap.RD_RESPONDER)) c[3] = c[3] or C3_RD_RESPONDER
        c[3] = c[3] or C3_MPDU_3895
        c[3] = c[3] or ((caps.maximumAmpduLengthExponent shl C3_AMPDU_EXP_SHIFT) and C3_AMPDU_EXP_MASK)
        c[3] = c[3] or ((caps.ampduMss shl C3_MIN_START_SHIFT) and C3_MIN_START_MASK)
        // octet 4
        if (has(Cap.UPLINK_SYNC)) c[4] = c[4] or C4_UPLINK_SYNC
        if (has(Cap.DYNAMIC_AID)) c[4] = c[4] or C4_DYNAMIC_AID
        if (has(Cap.BAT)) c[4] = c[4] or C4_BAT
        if (has(Cap.TIM_ADE)) c[4] = c[4] or C4_TIME_ADE
        // non-TIM mode additionally needs the vif option (off for a mesh point)
        if (has(Cap.GROUP_AID)) c[4] = c[4] or C4_GROUP_AID
        // AP / mesh point: mixed support leaves the field clear, otherwise the single supported type
        if (has(Cap.STA_TYPE_SENSOR) && has(Cap.STA_TYPE_NON_SENSOR)) c[4] = c[4] and C4_STA_TYPE_MASK.inv()
        else if (has(Cap.STA_TYPE_SENSOR)) c[4] = c[4] or C4_STA_SENSOR
        else if (has(Cap.STA_TYPE_NON_SENSOR)) c[4] = c[4] or C4_STA_NON_SENSOR
        // octet 5
        if (has(Cap.CAC)) c[5] = c[5] or C5_CAC
        if (has(Cap.DAC)) c[5] = c[5] or C5_DAC
        if (has(Cap.AMSDU)) c[5] = c[5] or C5_AMSDU
        if (has(Cap.AMPDU)) c[5] = c[5] or C5_AMPDU
        if (has(Cap.ASYMMETRIC_BA_SUPPORT)) c[5] = c[5] or C5_ASYMMETRIC_BA
        if (has(Cap.FLOW_CONTROL)) c[5] = c[5] or C5_FLOW_CONTROL
        // octet 6
        if (has(Cap.OBSS_MITIGATION)) c[6] = c[6] or C6_OBSS
        if (has(Cap.FRAGMENT_BA)) c[6] = c[6] or C6_FRAGMENT_BA
        if (has(Cap.NDP_PSPOLL)) c[6] = c[6] or C6_NDP_PS_POLL
        if (has(Cap.RAW)) c[6] = c[6] or C6_RAW
        if (has(Cap.TXOP_SHARING_IMPLICIT_ACK)) c[6] = c[6] or C6_TXOP_SHARING_IMP_ACK
        if (has(Cap.HTC_VHT_MFB)) c[6] = c[6] or C6_VHT_LINK_ADAPT
        // octet 7
        if (has(Cap.TACK_AS_PSPOLL)) c[7] = c[7] or C7_TACK_AS_PS_POLL
        if (has(Cap.DUPLICATE_1MHZ)) c[7] = c[7] or C7_DUP_1MHZ
        // the driver sets the duplicate-1MHz bit for MCS_NEGOTIATION too (an upstream quirk, kept for parity)
        if (has(Cap.MCS_NEGOTIATION)) c[7] = c[7] or C7_DUP_1MHZ
        if (has(Cap.CONTROL_RESPONSE_PREAMBLE_1MHZ)) c[7] = c[7] or C7_1MHZ_CTL_RESPONSE_PREAMBLE
        if (has(Cap.NDP_BEAMFORMING_REPORT)) c[7] = c[7] or C7_NDP_BFING_REPORT_POLL
        if (has(Cap.UNSOLICIT_DYNAMIC_AID)) c[7] = c[7] or C7_UNSOLICITED_DYN_AID
        if (has(Cap.SECTOR_TRAINING)) c[7] = c[7] or C7_SECTOR_TRAINING
        if (has(Cap.TMP_PS_MODE_SWITCH)) c[7] = c[7] or C7_TEMP_PS_MODE_SWITCH
        // octet 8
        if (has(Cap.BDT)) c[8] = c[8] or C8_BDT
        if (has(Cap.TWT_REQUESTER)) c[8] = c[8] or C8_TWT_REQUEST
        if (has(Cap.TWT_RESPONDER)) c[8] = c[8] or C8_TWT_RESPOND
        if (has(Cap.PV1)) c[8] = c[8] or C8_PV1
        // octet 9
        if (has(Cap.LINK_ADAPTATION_WO_NDP_CMAC)) c[9] = c[9] or C9_LINK_ADAPT_PER_CONTROL_RESPONSE

        // morse_mac_update_custom_s1g_capab: drop what the driver configuration disables
        if (!options.enableSgiRc) c[0] = c[0] and C0_SGI_ALL.inv()
        if (!options.enableTravPilot) c[2] = c[2] and C2_TRAV_MASK.inv()
        if (!options.enableAmpdu) {
            c[3] = c[3] and (C3_MAX_MPDU_LEN_MASK or C3_AMPDU_EXP_MASK or C3_MIN_START_MASK).inv()
            c[5] = c[5] and C5_AMPDU.inv()
        }
        if (c[4] and C4_STA_TYPE_MASK == 0) { // chip supports both: the configured type decides
            c[4] = c[4] or if (options.staType == S1gStaType.SENSOR) C4_STA_SENSOR else C4_STA_NON_SENSOR
        }
        if (!options.cacEnabled) c[5] = c[5] and C5_CAC.inv()

        // Supported S1G-MCS and NSS Set (5 octets): 2 bits per spatial stream, then the same for TX
        // morse_mac_set_s1g_capab: MCS8 *or* MCS9 selects "0-9", otherwise "0-8"
        val mapEntry = if (has(Cap.MCS9) || has(Cap.MCS8)) MCS_0_9 else MCS_0_8
        var rx = 0
        for (i in 0 until 4) {
            val streams = i + 1
            val supported = streams == 1 || (streams == 2 && has(Cap.SS_2)) || (streams == 3 && has(Cap.SS_3)) || (streams == 4 && has(Cap.SS_4))
            rx = rx or ((if (supported) mapEntry else MCS_NONE) shl (i * 2))
        }
        val mcs = intArrayOf(rx and 0xFF, 0, (rx shl 1) and 0xFE, (rx shr 7) and 0x01, 0)

        return ByteArray(SIZE) { i -> (if (i < 10) c[i] else mcs[i - 10]).toByte() }
    }
}
