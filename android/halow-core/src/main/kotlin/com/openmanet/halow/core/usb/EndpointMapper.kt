// SPDX-License-Identifier: GPL-2.0-or-later
//
// Port of morse_detect_endpoints() — morse_driver tag mm8108-2.2.3, usb.c:677-802.
package com.openmanet.halow.core.usb

/** usb.c:45-52 enum morse_usb_endpoints. */
enum class MorseEndpointRole { CMD, INT, MEM_RD, MEM_WR, REG_RD, REG_WR }

/**
 * Result of mapping one interface's endpoints to Morse roles.
 *
 * [regRd]/[regWr] are optional in the Linux driver (it only requires MEM_RD, MEM_WR and INT),
 * and nothing in usb.c ever uses them for transfers — they are recorded for completeness.
 */
data class EndpointMap(
    val memRd: UsbEndpointInfo,
    val memWr: UsbEndpointInfo,
    val regRd: UsbEndpointInfo?,
    val regWr: UsbEndpointInfo?,
    val int: UsbEndpointInfo,
) {
    /** usb.c:786-788: "Assign command to memory out end point". */
    val cmd: UsbEndpointInfo get() = memWr

    fun roleOf(ep: UsbEndpointInfo): List<MorseEndpointRole> = buildList {
        if (ep == cmd) add(MorseEndpointRole.CMD)
        if (ep == int) add(MorseEndpointRole.INT)
        if (ep == memRd) add(MorseEndpointRole.MEM_RD)
        if (ep == memWr) add(MorseEndpointRole.MEM_WR)
        if (ep == regRd) add(MorseEndpointRole.REG_RD)
        if (ep == regWr) add(MorseEndpointRole.REG_WR)
    }
}

sealed interface EndpointMapResult {
    data class Ok(val map: EndpointMap) : EndpointMapResult

    /** Mirrors the -ENODEV exits of morse_detect_endpoints(). */
    data class Failed(val reason: Reason, val detail: String) : EndpointMapResult

    enum class Reason {
        /** usb.c:730: need both a bulk IN (MEM_RD) and a bulk OUT (MEM_WR). */
        MISSING_MEM_ENDPOINTS,

        /** usb.c:736: need an interrupt IN endpoint. */
        MISSING_INTERRUPT,

        /** usb.c:742: interrupt endpoint wMaxPacketSize must be >= 8. */
        INTERRUPT_TOO_SMALL,
    }
}

object EndpointMapper {
    /** MORSE_EP_INT_BUFFER_SIZE, usb.c:21 — also the minimum INT wMaxPacketSize (usb.c:742). */
    const val MIN_INT_MAX_PACKET = 8

    /**
     * Walk [endpoints] in descriptor order exactly like usb.c:685-710:
     *  - first bulk IN  -> MEM_RD, second bulk IN  -> REG_RD, any further bulk IN ignored
     *  - first bulk OUT -> MEM_WR, second bulk OUT -> REG_WR, any further bulk OUT ignored
     *  - interrupt IN   -> INT; unlike the bulk cases this is an unconditional assignment, so if
     *    a descriptor ever lists two interrupt-IN endpoints the LAST one wins (replicated here).
     * Then apply the three validity checks in the same order as usb.c:730-745.
     */
    fun map(endpoints: List<UsbEndpointInfo>): EndpointMapResult {
        var memRd: UsbEndpointInfo? = null
        var regRd: UsbEndpointInfo? = null
        var memWr: UsbEndpointInfo? = null
        var regWr: UsbEndpointInfo? = null
        var int: UsbEndpointInfo? = null

        for (ep in endpoints) {
            when {
                ep.isBulkIn -> when {
                    memRd == null -> memRd = ep
                    regRd == null -> regRd = ep
                }
                ep.isBulkOut -> when {
                    memWr == null -> memWr = ep
                    regWr == null -> regWr = ep
                }
                ep.isInterruptIn -> int = ep
            }
        }

        if (memRd == null || memWr == null) {
            return EndpointMapResult.Failed(
                EndpointMapResult.Reason.MISSING_MEM_ENDPOINTS,
                "bulk IN present=${memRd != null}, bulk OUT present=${memWr != null}",
            )
        }
        if (int == null) {
            return EndpointMapResult.Failed(
                EndpointMapResult.Reason.MISSING_INTERRUPT,
                "no interrupt IN endpoint",
            )
        }
        if (int.maxPacketSize < MIN_INT_MAX_PACKET) {
            return EndpointMapResult.Failed(
                EndpointMapResult.Reason.INTERRUPT_TOO_SMALL,
                "interrupt IN wMaxPacketSize=${int.maxPacketSize} < $MIN_INT_MAX_PACKET",
            )
        }
        return EndpointMapResult.Ok(EndpointMap(memRd, memWr, regRd, regWr, int))
    }

    /**
     * Linux probes every interface and keeps the first one whose endpoints satisfy [map]
     * (usb.c:804+ runs per interface; usb.c:848 returns -ENODEV for the others), always using
     * `cur_altsetting`, i.e. alternate setting 0. Same policy here.
     */
    fun mapDevice(interfaces: List<UsbInterfaceInfo>): Pair<UsbInterfaceInfo, EndpointMap>? {
        for (intf in interfaces.filter { it.alternateSetting == 0 }) {
            val r = map(intf.endpoints)
            if (r is EndpointMapResult.Ok) return intf to r.map
        }
        return null
    }
}
