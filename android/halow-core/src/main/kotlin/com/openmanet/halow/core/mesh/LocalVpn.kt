// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

/**
 * Decides when the app brings up the VPN interface for the LongWave mesh by itself, when the tailnet
 * has not.
 *
 * Why this exists: the dongle has no Android network. The mesh reaches the phone's apps (ATAK
 * among them) only through the VPN interface, and that interface used to exist only while the
 * tailnet was connected, which needs a login and an internet path to the control server. With no
 * internet, a base station that is offline, an expired key or a phone that never logged in, the
 * dongle's mesh was unusable even between two phones standing next to each other.
 *
 * The rule: when the mesh is up, nothing holds the VPN interface, the app is allowed to create one
 * and the person has not turned this off, start it. A start that did not stick is retried no more
 * often than every [retryGapMs] (Android may refuse a background start; do not spin on it).
 *
 * Pure logic with an injected clock; the caller polls [shouldStart] and does the starting.
 */
class LocalVpn(private val retryGapMs: Long = 15_000) {
    private var lastAttemptMs: Long? = null

    /**
     * @param enabled the setting "keep the mesh available without the tailnet"
     * @param meshUp the mesh is joined and the phone has an address on it
     * @param vpnPresent some VPN interface already exists (the tailnet's or an earlier mesh one)
     * @param permitted the app holds Android's VPN permission (it can create the interface silently)
     */
    @Synchronized
    fun shouldStart(
        nowMs: Long,
        enabled: Boolean,
        meshUp: Boolean,
        vpnPresent: Boolean,
        permitted: Boolean,
    ): Boolean {
        if (!enabled || !meshUp || !permitted) return false
        if (vpnPresent) {
            lastAttemptMs = null // it stuck (or someone else has it): the next loss starts fresh
            return false
        }
        val last = lastAttemptMs
        if (last != null && nowMs - last < retryGapMs) return false
        lastAttemptMs = nowMs
        return true
    }
}
