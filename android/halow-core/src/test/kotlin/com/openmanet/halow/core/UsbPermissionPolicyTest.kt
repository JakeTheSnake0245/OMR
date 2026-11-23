// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.usb.UsbPermissionPolicy
import com.openmanet.halow.core.usb.UsbPermissionPolicy.Trigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UsbPermissionPolicyTest {

    @Test
    fun `first request at startup is allowed`() {
        assertTrue(UsbPermissionPolicy().shouldRequest(0, Trigger.STARTUP))
    }

    @Test
    fun `startup and the first onResume arriving together ask only once`() {
        val p = UsbPermissionPolicy()
        assertTrue(p.shouldRequest(0, Trigger.STARTUP))
        assertFalse(p.shouldRequest(300, Trigger.FOREGROUND))
    }

    @Test
    fun `a dialog lost to the login screen is asked again when the app returns to the front`() {
        // the bug: login activity covered the dialog; nothing ever re-asked until a replug
        val p = UsbPermissionPolicy()
        assertTrue(p.shouldRequest(0, Trigger.STARTUP))
        assertFalse(p.shouldRequest(500, Trigger.FOREGROUND)) // login appears
        assertTrue(p.shouldRequest(20_000, Trigger.FOREGROUND)) // back from login
        assertTrue(p.shouldRequest(40_000, Trigger.FOREGROUND)) // and again if it was lost again
    }

    @Test
    fun `repeated explicit denials stop the automatic nagging`() {
        val p = UsbPermissionPolicy()
        assertTrue(p.shouldRequest(0, Trigger.STARTUP)); p.onDenied()
        assertTrue(p.shouldRequest(10_000, Trigger.FOREGROUND)); p.onDenied()
        assertTrue(p.gaveUp)
        assertFalse(p.shouldRequest(60_000, Trigger.FOREGROUND))
        assertFalse(p.shouldRequest(120_000, Trigger.STARTUP))
    }

    @Test
    fun `the user tapping Probe always asks and clears the denial count`() {
        val p = UsbPermissionPolicy()
        repeat(2) { p.shouldRequest(it * 10_000L, Trigger.FOREGROUND); p.onDenied() }
        assertTrue(p.gaveUp)
        assertTrue(p.shouldRequest(30_000, Trigger.USER))
        assertFalse(p.gaveUp)
        assertEquals(0, p.denials)
    }

    @Test
    fun `plugging in always asks, even right after a request`() {
        val p = UsbPermissionPolicy()
        assertTrue(p.shouldRequest(0, Trigger.STARTUP))
        assertTrue(p.shouldRequest(100, Trigger.ATTACH))
    }

    @Test
    fun `unplugging forgets everything`() {
        val p = UsbPermissionPolicy()
        repeat(2) { p.shouldRequest(it * 10_000L, Trigger.FOREGROUND); p.onDenied() }
        p.onDeviceGone()
        assertFalse(p.gaveUp)
        assertTrue(p.shouldRequest(20_001, Trigger.FOREGROUND))
    }

    @Test
    fun `a grant resets the denial count`() {
        val p = UsbPermissionPolicy()
        p.shouldRequest(0, Trigger.STARTUP); p.onDenied()
        p.onGranted()
        assertEquals(0, p.denials)
    }
}
