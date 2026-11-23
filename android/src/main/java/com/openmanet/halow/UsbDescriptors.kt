// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.hardware.usb.UsbDevice
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.HexDump
import com.openmanet.halow.core.usb.UsbDeviceInfo
import com.openmanet.halow.core.usb.UsbEndpointInfo
import com.openmanet.halow.core.usb.UsbInterfaceInfo

/** Converts android.hardware.usb objects into the platform-free model in :core. */
object UsbDescriptors {

  fun describe(device: UsbDevice): UsbDeviceInfo {
    val interfaces =
        (0 until device.interfaceCount).map { i ->
          val intf = device.getInterface(i)
          UsbInterfaceInfo(
              id = intf.id,
              alternateSetting = intf.alternateSetting,
              interfaceClass = intf.interfaceClass,
              interfaceSubclass = intf.interfaceSubclass,
              interfaceProtocol = intf.interfaceProtocol,
              endpoints =
                  (0 until intf.endpointCount).map { e ->
                    val ep = intf.getEndpoint(e)
                    UsbEndpointInfo(ep.address, ep.attributes, ep.maxPacketSize, ep.interval)
                  },
          )
        }
    return UsbDeviceInfo(
        vendorId = device.vendorId,
        productId = device.productId,
        deviceClass = device.deviceClass,
        deviceName = device.deviceName,
        // String descriptors / serial need the per-device grant on API 29+.
        manufacturer = safe { device.manufacturerName },
        product = safe { device.productName },
        serial = safe { device.serialNumber },
        interfaces = interfaces,
    )
  }

  private inline fun safe(block: () -> String?): String? =
      try {
        block()
      } catch (_: SecurityException) {
        null
      }

  /** Human-readable report: descriptors, endpoints and the Morse role each one maps to. */
  fun report(info: UsbDeviceInfo, rawDescriptors: ByteArray? = null): List<String> = buildList {
    add(
        "device ${info.deviceName}  VID:PID ${info.vidPid}" +
            if (info.isMorseMm810x) "  [matches morse_usb_table 325b:8100]" else "  [not 325b:8100]"
    )
    add(
        "  class=0x%02X  mfr=%s  product=%s  serial=%s"
            .format(
                info.deviceClass,
                info.manufacturer ?: "?",
                info.product ?: "?",
                info.serial ?: "?",
            )
    )
    for (intf in info.interfaces) {
      add(
          "  interface #${intf.id} alt ${intf.alternateSetting} " +
              "class=0x%02X/%02X/%02X endpoints=${intf.endpoints.size}"
                  .format(
                      intf.interfaceClass,
                      intf.interfaceSubclass,
                      intf.interfaceProtocol,
                  )
      )
      val mapped = (EndpointMapper.map(intf.endpoints) as? EndpointMapResult.Ok)?.map
      for (ep in intf.endpoints) {
        val roles = mapped?.roleOf(ep)?.joinToString("+") { it.name }
        add("    $ep" + (roles?.takeIf { it.isNotEmpty() }?.let { "  ->  $it" } ?: ""))
      }
      when (val r = EndpointMapper.map(intf.endpoints)) {
        is EndpointMapResult.Ok -> add("    mapping: OK (usable as Morse interface)")
        is EndpointMapResult.Failed -> add("    mapping: ${r.reason} — ${r.detail}")
      }
    }
    if (rawDescriptors != null) {
      add("  raw descriptors (${rawDescriptors.size} bytes):")
      rawDescriptors.toList().chunked(16).forEach { row ->
        add("    " + HexDump.format(row.toByteArray(), row.size, maxBytes = 16))
      }
    }
  }
}
