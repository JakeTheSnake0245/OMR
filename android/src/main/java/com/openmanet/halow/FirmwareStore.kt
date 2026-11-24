// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/**
 * App-private storage for the radio's firmware and BCF files.
 *
 * Nothing is committed to the repository: Morse's firmware licence only permits redistributing it
 * "complete, unmodified" with the SLA. A build made on a machine that has the files in
 * `android/radio-assets/radio/` (git-ignored, see build.gradle.kts) carries them inside the APK and
 * [seedBundled] copies them in on first run, so the person never imports anything. A build without
 * them still works: the files can be imported with the Storage Access Framework picker, or pushed
 * into this directory on a debug build.
 */
class FirmwareStore(private val context: Context) {
  val dir: File = File(context.filesDir, "firmware").also { it.mkdirs() }
  private val prefs = context.getSharedPreferences("halow", Context.MODE_PRIVATE)

  init {
    seedBundled()
  }

  /**
   * Copies the files bundled in the app (assets/radio) that are not in [dir] yet. A file with the
   * same name that was imported by hand is left alone; a copy that fails half way is removed.
   */
  private fun seedBundled() {
    val names =
        runCatching { context.assets.list("radio") }.getOrNull().orEmpty().filter {
          it.endsWith(".bin")
        }
    for (name in names) {
      val out = File(dir, name)
      if (out.isFile && out.length() > 0) continue
      runCatching {
            context.assets.open("radio/$name").use { input ->
              out.outputStream().use { o -> input.copyTo(o) }
            }
          }
          .onFailure { out.delete() }
    }
  }

  /**
   * True if the file [name] in [dir] differs from the one bundled in the app under that name, i.e. somebody replaced it
   * (a vendor's calibration file for this board). False if it is the bundled one, or there is nothing to compare.
   */
  fun isCustom(name: String): Boolean =
      runCatching {
            val bundled = context.assets.open("radio/$name").use { it.readBytes() }
            val have = File(dir, name).takeIf { it.isFile }?.readBytes() ?: return@runCatching false
            !bundled.contentEquals(have)
          }
          .getOrDefault(false)

  /** Puts [bytes] in place as the file [name] (written whole and moved, so a crash leaves the old one). */
  fun replace(name: String, bytes: ByteArray) {
    val tmp = File(dir, "$name.tmp")
    tmp.writeBytes(bytes)
    val out = File(dir, name)
    if (!tmp.renameTo(out)) {
      out.writeBytes(bytes)
      tmp.delete()
    }
  }

  /** Puts the file bundled in the app back as [name]. False if this build has no such file. */
  fun restoreBundled(name: String): Boolean =
      runCatching {
            replace(name, context.assets.open("radio/$name").use { it.readBytes() })
            true
          }
          .getOrDefault(false)

  /** True when this build carries firmware inside it (so the person has nothing to import). */
  fun hasBundled(): Boolean =
      runCatching { context.assets.list("radio") }.getOrNull().orEmpty().any {
        it.endsWith(".bin")
      }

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

  /**
   * The selected firmware, else the softMAC image a mesh needs (`mm8108*-rl.bin`), else a FullMAC
   * one (`-flm-`), which can boot the radio but not run the mesh.
   */
  fun firmwareFile(): File? =
      firmwareName?.let { File(dir, it).takeIf(File::isFile) }
          ?: files().firstOrNull { it.name.startsWith("mm8108") && "-flm" !in it.name }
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
