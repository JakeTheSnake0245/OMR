// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import com.openmanet.halow.core.net.Lease
import java.io.File

/**
 * The last DHCP lease of a mesh profile, kept in app-private storage so the next start can take the same address up at
 * once (see [Lease]). One small file per profile; written whole and moved into place, so a power cut or a crash leaves
 * the old lease or the new one, never half of one.
 */
object LeaseStore {
  /** The lease kept for [network], or null if there is none, it is unreadable, or it belongs to another network. */
  fun load(file: File, network: String): Lease? =
      try {
        if (!file.isFile) null else Lease.decode(file.readText())?.takeIf { it.network == network }
      } catch (_: Exception) {
        null
      }

  fun save(file: File, lease: Lease) {
    try {
      file.parentFile?.mkdirs()
      val tmp = File(file.parentFile, file.name + ".tmp")
      tmp.writeText(lease.encode())
      if (!tmp.renameTo(file)) {
        file.writeText(lease.encode())
        tmp.delete()
      }
    } catch (e: Exception) {
      HaLowLog.line("mesh: could not keep the lease: ${e.message}")
    }
  }
}
