// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.openmanet.halow.core.chip.Clock
import com.openmanet.halow.core.chip.DecodedChipId
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.usb.EndpointMap
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.usb.UsbDeviceInfo
import com.openmanet.halow.core.usb.UsbInterfaceInfo
import com.openmanet.halow.core.usb.UsbTrace
import libtailscale.Libtailscale

/**
 * An open, claimed connection to one dongle. Mirrors morse_usb_probe() (usb.c:804-930): detect
 * endpoints → validate chip ID → (later, via [hw]) firmware boot → interrupt endpoint.
 */
class DongleSession
private constructor(
    val device: UsbDevice,
    val info: UsbDeviceInfo,
    val interfaceInfo: UsbInterfaceInfo,
    val endpoints: EndpointMap,
    val bus: MorseBus,
    val hw: MorseHw,
    private val connection: UsbDeviceConnection,
    private val claimed: UsbInterface,
    private val intEndpoint: UsbEndpoint,
) : AutoCloseable {

  private var reader: InterruptReader? = null
  val interrupts: InterruptReader?
    get() = reader

  /**
   * Chip ID via the bus.h wrapper, so it still works on a chip that is already running
   * (restricted).
   */
  fun readChipId(): DecodedChipId = hw.validateChip()

  /**
   * usb.c:920 morse_usb_enable_int(): keep the interrupt request queued and run [hw] IRQ handling
   * on completions.
   */
  fun startInterrupts(log: (String) -> Unit, onFatal: (String) -> Unit) {
    stopInterrupts()
    reader =
        InterruptReader(connection, intEndpoint, { hw.irqPump() }, onFatal, log).also { it.start() }
  }

  fun stopInterrupts() {
    reader?.stop()
    reader = null
  }

  /**
   * USBDEVFS_RESET on the dongle's descriptor (the kernel resets the device, as if it were unplugged and plugged
   * back in). A dongle that stopped answering over USB often answers again afterwards. Null on success, else the
   * error; callers carry on either way.
   */
  fun resetBus(): String? =
      try {
        Libtailscale.usbReset(connection.fileDescriptor).ifEmpty { null }
      } catch (e: Throwable) {
        e.toString()
      }

  override fun close() {
    // Order matters: stop new bus ops first, then the IRQ pump, then release the interface and the
    // fd.
    bus.markDetached()
    hw.setState(MorseHw.State.STOPPED)
    stopInterrupts()
    runCatching { connection.releaseInterface(claimed) }
    runCatching { connection.close() }
  }

  sealed interface OpenResult {
    data class Opened(val session: DongleSession, val rawDescriptors: ByteArray?) : OpenResult

    data class Failed(
        val message: String,
        val info: UsbDeviceInfo? = null,
        val rawDescriptors: ByteArray? = null,
    ) : OpenResult
  }

  companion object {
    fun open(
        usbManager: UsbManager,
        device: UsbDevice,
        trace: UsbTrace,
        config: MorseHw.Config,
        log: (String) -> Unit,
    ): OpenResult {
      if (!usbManager.hasPermission(device)) {
        return OpenResult.Failed("no USB permission for ${device.deviceName}")
      }
      val connection =
          usbManager.openDevice(device)
              ?: return OpenResult.Failed("UsbManager.openDevice() returned null")

      var info: UsbDeviceInfo? = null
      val raw: ByteArray? = runCatching { connection.rawDescriptors }.getOrNull()
      try {
        info = UsbDescriptors.describe(device)

        val (intfInfo, map) =
            EndpointMapper.mapDevice(info.interfaces)
                ?: run {
                  connection.close()
                  return OpenResult.Failed(
                      "no interface at alt 0 satisfies morse_detect_endpoints() " +
                          "(need bulk IN + bulk OUT + interrupt IN with maxp >= 8)",
                      info,
                      raw,
                  )
                }

        val claimed =
            (0 until device.interfaceCount)
                .map { device.getInterface(it) }
                .first { it.id == intfInfo.id && it.alternateSetting == intfInfo.alternateSetting }

        // force=true: detach any kernel driver bound to it (vendor-specific, so normally none).
        if (!connection.claimInterface(claimed, true)) {
          connection.close()
          return OpenResult.Failed("claimInterface(#${claimed.id}) failed", info, raw)
        }

        val endpointObjs = (0 until claimed.endpointCount).map { claimed.getEndpoint(it) }
        val intEp = endpointObjs.first { it.address == map.int.address }
        val bus = MorseBus(AndroidRawUsb(connection, endpointObjs), map, trace)
        val hw = MorseHw(bus, Clock.System, config) { log("hw   $it") }
        return OpenResult.Opened(
            DongleSession(device, info, intfInfo, map, bus, hw, connection, claimed, intEp),
            raw,
        )
      } catch (t: Throwable) {
        runCatching { connection.close() }
        return OpenResult.Failed("open failed: $t", info, raw)
      }
    }
  }
}
