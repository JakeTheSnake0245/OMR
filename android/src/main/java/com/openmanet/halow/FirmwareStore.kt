// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/**
 * App-private storage for the user's firmware and BCF files. Nothing is bundled with the app:
 * Morse's firmware licence only permits redistributing it "complete, unmodified" with the SLA, so
 * the user supplies the files (Storage Access Framework picker, or `adb push` into this directory).
 */
class FirmwareStore(context: Context) {
  val dir: File = File(context.filesDir, "firmware").also { it.mkdirs() }
  private val prefs = context.getSharedPreferences("halow", Context.MODE_PRIVATE)

  fun files(): List<File> =
      dir.listFiles { f -> f.isFile && f.name.endsWith(".bin") }?.sortedBy { it.name }
          ?: emptyList()

  var firmwareName: String?
    get() = prefs.getString("fw_name", null)
    set(v) = prefs.edit().putString("fw_name", v).apply()

  var bcfName: String?
    get() = prefs.getString("bcf_name", null)
    set(v) = prefs.edit().putString("bcf_name", v).apply()

  var autoBoot: Boolean
    get() = prefs.getBoolean("auto_boot", true)
    set(v) = prefs.edit().putBoolean("auto_boot", v).apply()

  var country: String
    get() = prefs.getString("country", "US") ?: "US"
    set(v) = prefs.edit().putString("country", v.uppercase().take(2)).apply()

  /** The selected firmware, else the first `mm8108*-flm-*.bin` found (P1 targets FullMAC). */
  fun firmwareFile(): File? =
      firmwareName?.let { File(dir, it).takeIf(File::isFile) }
          ?: files().firstOrNull { it.name.startsWith("mm8108") && "-flm" in it.name }

  /** The selected BCF, else the only `bcf_*.bin` present. */
  fun bcfFile(): File? =
      bcfName?.let { File(dir, it).takeIf(File::isFile) }
          ?: files().filter { it.name.startsWith("bcf") }.singleOrNull()

  /**
   * A BCF whose name matches the OTP board type (morse_bcf_request, firmware.c:1429), if imported.
   */
  fun bcfFor(boardTypeName: String?): File? = boardTypeName?.let {
    File(dir, it).takeIf(File::isFile)
  }

  /**
   * Copy a picked document into [dir]; returns the stored file. Refuses anything implausibly large.
   */
  fun import(resolver: ContentResolver, uri: Uri): File {
    val name = displayName(resolver, uri) ?: "imported_${System.currentTimeMillis()}.bin"
    val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val out = File(dir, safe)
    resolver.openInputStream(uri)?.use { input ->
      out.outputStream().use { o ->
        var total = 0L
        val buf = ByteArray(64 * 1024)
        while (true) {
          val n = input.read(buf)
          if (n < 0) break
          total += n
          if (total > MAX_FILE_BYTES) {
            out.delete()
            throw IllegalArgumentException(
                "file is larger than ${MAX_FILE_BYTES / 1024 / 1024} MiB"
            )
          }
          o.write(buf, 0, n)
        }
      }
    } ?: throw IllegalArgumentException("cannot open $uri")
    return out
  }

  private fun displayName(resolver: ContentResolver, uri: Uri): String? =
      resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
      }

  companion object {
    const val MAX_FILE_BYTES = 8L * 1024 * 1024
  }
}
