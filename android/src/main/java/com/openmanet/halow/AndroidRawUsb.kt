// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import com.openmanet.halow.core.usb.RawUsb
import com.openmanet.halow.core.usb.UsbEndpointInfo

/**
 * [RawUsb] over the Android USB Host API. Synchronous [UsbDeviceConnection.bulkTransfer] is the
 * analogue of the Linux driver's submit-URB-and-wait with a timeout (usb.c:310-327). Callers
 * (MorseBus) already cap transfers at 16 KiB, the historical bulkTransfer limit.
 *
 * Must not be called on the main thread.
 */
class AndroidRawUsb(
    private val connection: UsbDeviceConnection,
    endpoints: Collection<UsbEndpoint>,
) : RawUsb {

  private val byAddress: Map<Int, UsbEndpoint> = endpoints.associateBy { it.address }

  override fun bulkOut(ep: UsbEndpointInfo, data: ByteArray, length: Int, timeoutMs: Int): Int {
    val e = byAddress[ep.address] ?: return -1
    return connection.bulkTransfer(e, data, 0, length, timeoutMs)
  }

  override fun bulkIn(ep: UsbEndpointInfo, buffer: ByteArray, length: Int, timeoutMs: Int): Int {
    val e = byAddress[ep.address] ?: return -1
    return connection.bulkTransfer(e, buffer, 0, length, timeoutMs)
  }
}
