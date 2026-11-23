// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.mesh.AutoStart
import com.openmanet.halow.core.mesh.AutoStart.Mesh
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoStartTest {

    private fun AutoStart.ask(
        now: Long,
        mesh: Mesh,
        radio: Boolean = true,
        enabled: Boolean = true,
    ) = shouldStart(now, radio, mesh, enabled)

    @Test
    fun `a running radio with a stopped mesh starts it`() {
        assertTrue(AutoStart().ask(0, Mesh.STOPPED))
    }

    @Test
    fun `nothing starts while the radio is not running`() {
        val a = AutoStart()
        assertFalse(a.ask(0, Mesh.STOPPED, radio = false))
    }

    @Test
    fun `a mesh that is starting or running is left alone`() {
        val a = AutoStart()
        assertFalse(a.ask(0, Mesh.STARTING))
        assertFalse(a.ask(1_000, Mesh.RUNNING))
    }

    @Test
    fun `switched off in the settings means never`() {
        assertFalse(AutoStart().ask(0, Mesh.STOPPED, enabled = false))
    }

    @Test
    fun `a mesh the person stopped stays stopped while the radio keeps running`() {
        val a = AutoStart()
        a.userStopped = true
        assertFalse(a.ask(0, Mesh.STOPPED))
        assertFalse(a.ask(120_000, Mesh.STOPPED))
    }

    @Test
    fun `unplugging the dongle re-arms an auto-start the person had stopped`() {
        val a = AutoStart()
        a.userStopped = true
        assertFalse(a.ask(0, Mesh.STOPPED))
        assertFalse(a.ask(1_000, Mesh.STOPPED, radio = false)) // unplugged
        assertTrue(a.ask(30_000, Mesh.STOPPED)) // plugged in again and booted
    }

    @Test
    fun `a failed start is retried only after the back-off`() {
        val a = AutoStart(firstRetryMs = 5_000)
        assertFalse(a.ask(0, Mesh.FAILED)) // seen failing: wait
        assertFalse(a.ask(4_999, Mesh.FAILED))
        assertTrue(a.ask(5_000, Mesh.FAILED))
    }

    @Test
    fun `each consecutive failure doubles the wait up to the cap`() {
        val a = AutoStart(firstRetryMs = 5_000, maxBackoffMs = 20_000)
        var now = 0L
        val waits = mutableListOf<Long>()
        repeat(5) {
            // the mesh fails, the back-off runs, the controller is asked again and fails again
            a.ask(now, Mesh.STARTING) // so the next FAILED is a new one
            a.ask(now, Mesh.FAILED)
            val start = now
            while (!a.ask(now, Mesh.FAILED)) now += 1_000
            waits += now - start
        }
        assertTrue(waits == listOf(5_000L, 10_000L, 20_000L, 20_000L, 20_000L), "waits were $waits")
    }

    @Test
    fun `a mesh that comes up resets the back-off`() {
        val a = AutoStart(firstRetryMs = 5_000)
        a.ask(0, Mesh.FAILED)
        a.ask(0, Mesh.FAILED)
        a.ask(10_000, Mesh.RUNNING)
        a.ask(20_000, Mesh.STARTING)
        a.ask(20_000, Mesh.FAILED) // fails again: first-failure wait, not a longer one
        assertFalse(a.ask(24_999, Mesh.FAILED))
        assertTrue(a.ask(25_000, Mesh.FAILED))
    }

    @Test
    fun `a start refused outright backs off the same way`() {
        val a = AutoStart(firstRetryMs = 5_000)
        assertTrue(a.ask(0, Mesh.STOPPED))
        a.startRefused(0) // for instance: no active profile yet
        assertFalse(a.ask(1_000, Mesh.STOPPED))
        assertTrue(a.ask(5_000, Mesh.STOPPED))
    }

    @Test
    fun `the person starting the mesh again clears a stop`() {
        val a = AutoStart()
        a.userStopped = true
        a.userStopped = false // what MeshController.start() does
        assertTrue(a.ask(0, Mesh.STOPPED))
    }
}
