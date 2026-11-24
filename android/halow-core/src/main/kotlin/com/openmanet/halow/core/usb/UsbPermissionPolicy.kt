// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.usb

/**
 * Decides when to (re-)show Android's "allow this app to use the USB device?" dialog.
 *
 * Why this exists: the dialog is easily lost. On first launch OpenMANET_Route also shows its tailnet
 * login and VPN prompts, and whichever activity arrives last covers the dialog and it silently goes
 * away — no result is delivered, so asking "once per plug-in" left the user stuck until they replugged.
 * The rule instead is: ask whenever the app is in front and still has no permission, but
 *  - never twice within [minGapMs] (startup + first onResume arrive together),
 *  - stop after [maxAutoDenials] explicit "don't allow" answers, until the user acts (Probe) or replugs.
 */
class UsbPermissionPolicy(
    private val minGapMs: Long = 2_000,
    private val maxAutoDenials: Int = 2,
) {
    enum class Trigger {
        /** App process just started with the dongle already plugged in. */
        STARTUP,

        /** The UI came to the foreground (onResume). */
        FOREGROUND,

        /** The dongle was just plugged in (system also offers to open the app). */
        ATTACH,

        /** The user tapped Probe. */
        USER,

        /** The radio stopped answering while the dongle is still listed; the app is opening it again (see [RadioRecovery]). */
        RECOVERY,
    }

    private var lastRequestMs: Long? = null

    var denials = 0
        private set

    /** True if the caller should call UsbManager.requestPermission() now. Records the request if so. */
    fun shouldRequest(nowMs: Long, trigger: Trigger): Boolean {
        val explicit = trigger == Trigger.USER || trigger == Trigger.ATTACH
        val gapOk = lastRequestMs?.let { nowMs - it >= minGapMs } ?: true
        val ok = explicit || (denials < maxAutoDenials && gapOk)
        if (ok) {
            lastRequestMs = nowMs
            if (explicit) denials = 0
        }
        return ok
    }

    fun onGranted() {
        denials = 0
    }

    fun onDenied() {
        denials++
    }

    /** Unplugged: the next plug-in starts from a clean slate. */
    fun onDeviceGone() {
        denials = 0
        lastRequestMs = null
    }

    /** True once automatic re-asking has stopped, so the UI can tell the user how to be asked again. */
    val gaveUp: Boolean get() = denials >= maxAutoDenials
}
