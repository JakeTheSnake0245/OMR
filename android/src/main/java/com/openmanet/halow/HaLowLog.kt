// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import android.util.Log
import com.openmanet.halow.core.usb.HexDump
import com.openmanet.halow.core.usb.UsbTrace
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * In-memory log shown on the HaLow page and mirrored to logcat (tag "HaLow"). The on-screen text is
 * a throttled tail: a firmware load emits thousands of USB trace lines and re-laying-out the whole
 * log for each one froze the UI. The full log stays in logcat and in [snapshot].
 */
object HaLowLog {
  private const val TAG = "HaLow"
  private const val MAX_CHARS = 200_000
  private const val VIEW_CHARS = 30_000
  private const val REFRESH_MS = 250L

  private val sb = StringBuilder()
  private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val _tail = MutableStateFlow("")
  private var refreshQueued = false

  /** The last ~30 KB, refreshed at most four times a second. */
  val tail: StateFlow<String> = _tail

  fun line(text: String) {
    Log.i(TAG, text)
    synchronized(this) {
      sb.append(fmt.format(Date())).append("  ").append(text).append('\n')
      if (sb.length > MAX_CHARS) sb.delete(0, sb.length - MAX_CHARS * 3 / 4)
      if (refreshQueued) return
      refreshQueued = true
    }
    scope.launch {
      delay(REFRESH_MS)
      val t =
          synchronized(this@HaLowLog) {
            refreshQueued = false
            tailLocked()
          }
      _tail.value = t
    }
  }

  fun lines(texts: List<String>) = texts.forEach(::line)

  @Synchronized fun snapshot(): String = sb.toString()

  private fun tailLocked(): String {
    if (sb.length <= VIEW_CHARS) return sb.toString()
    val from = sb.indexOf("\n", sb.length - VIEW_CHARS)
    return sb.substring(if (from < 0) sb.length - VIEW_CHARS else from + 1)
  }
}

/** morse_usb_buff_log() — every USB transaction, in hex, behind a flag. */
class HaLowTrace : UsbTrace {
  @Volatile var on: Boolean = false

  override val enabled: Boolean
    get() = on

  override fun log(tag: String, data: ByteArray, length: Int) {
    HaLowLog.line("usb  $tag($length) ${HexDump.format(data, length)}")
  }
}
