// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

/**
 * Decides when the app starts the LongWave mesh by itself.
 *
 * Why this exists: the radio boots on its own when the dongle is plugged in, but the mesh used to
 * start only from a button inside the radio settings. Someone in the field with a plugged-in dongle
 * had a running radio and no mesh, and nothing on the main screens to say how to get one.
 *
 * The rule: while the radio is running and the mesh is stopped or has failed, start it, unless
 *  - the person stopped it on purpose (that holds until the dongle is unplugged or the radio reboots,
 *    or they start the mesh again),
 *  - auto-start is switched off in the settings,
 *  - a recent attempt failed: wait [firstRetryMs], doubling for each consecutive failure up to
 *    [maxBackoffMs], so a start that keeps failing never spins the radio.
 * A mesh that comes up resets the back-off.
 *
 * Pure logic with an injected clock; the caller polls [shouldStart] and does the starting.
 */
class AutoStart(
    private val firstRetryMs: Long = 5_000,
    private val maxBackoffMs: Long = 60_000,
) {
    /** The mesh controller's phases, mirrored so this class has no Android dependency. */
    enum class Mesh {
        STOPPED,
        STARTING,
        RUNNING,
        FAILED,
    }

    /** Set when the person presses Stop; cleared when they press Start or the radio goes away. */
    @Volatile var userStopped = false

    private var failures = 0
    private var notBeforeMs = 0L
    private var last = Mesh.STOPPED

    /** True when the caller should start the mesh now. */
    @Synchronized
    fun shouldStart(nowMs: Long, radioRunning: Boolean, mesh: Mesh, enabled: Boolean): Boolean {
        if (!radioRunning) {
            // Unplugged, or rebooting: whatever the person stopped earlier is a new situation now.
            userStopped = false
            last = Mesh.STOPPED
            return false
        }
        if (mesh == Mesh.RUNNING) {
            failures = 0
            notBeforeMs = 0
        }
        // A start that was accepted and then failed on its own: count it once, when it is first seen.
        if (mesh == Mesh.FAILED && last != Mesh.FAILED) recordFailure(nowMs)
        last = mesh
        if (mesh != Mesh.STOPPED && mesh != Mesh.FAILED) return false
        if (!enabled || userStopped) return false
        return nowMs >= notBeforeMs
    }

    /** The caller's attempt to start was refused outright (no profile, wrong country, ...). */
    @Synchronized
    fun startRefused(nowMs: Long) = recordFailure(nowMs)

    private fun recordFailure(nowMs: Long) {
        failures++
        val shift = (failures - 1).coerceAtMost(20)
        notBeforeMs = nowMs + (firstRetryMs shl shift).coerceAtMost(maxBackoffMs)
    }
}
