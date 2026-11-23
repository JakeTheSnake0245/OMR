// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.radio.RadioConfig
import com.openmanet.halow.core.radio.S1gChannels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** dot11ah/s1g_channels_rules.c us_s1g_channels + the OpenMANET join-card defaults. */
class RadioConfigTest {

    @Test
    fun `US plan has the same 48 channels as the driver table`() {
        assertEquals(48, S1gChannels.US.size)
        assertEquals(26, S1gChannels.channelsFor("US", 1).size)
        assertEquals(13, S1gChannels.channelsFor("US", 2).size)
        assertEquals(6, S1gChannels.channelsFor("US", 4).size)
        assertEquals(3, S1gChannels.channelsFor("US", 8).size)
    }

    @Test
    fun `centre frequencies match the driver table`() {
        // CHANS1GHZ(46, 925, 0 ...) 2 MHz; CHANS1GHZ(1, 902, 500 ...) 1 MHz; CHANS1GHZ(44, 924, 0 ...) 8 MHz
        assertEquals(925.0, S1gChannels.find("US", 46, 2)!!.centerMhz)
        assertEquals(902.5, S1gChannels.find("US", 1, 1)!!.centerMhz)
        assertEquals(927.5, S1gChannels.find("US", 51, 1)!!.centerMhz)
        assertEquals(924.0, S1gChannels.find("US", 44, 8)!!.centerMhz)
        assertEquals(907.0, S1gChannels.find("US", 10, 2)!!.centerMhz) // the channel in the Oct-10 node export
    }

    @Test
    fun `a channel only exists at its own bandwidth`() {
        assertNull(S1gChannels.find("US", 46, 1))
        assertNull(S1gChannels.find("US", 46, 4))
        assertNull(S1gChannels.find("US", 47 + 100, 2))
    }

    @Test
    fun `labels read naturally`() {
        assertEquals("ch 46 · 925 MHz", S1gChannels.find("US", 46, 2)!!.label)
        assertEquals("ch 1 · 902.5 MHz", S1gChannels.find("US", 1, 1)!!.label)
    }

    @Test
    fun `defaults are the OpenMANET join card and validate`() {
        val c = RadioConfig()
        assertEquals("US", c.country); assertEquals(46, c.channel); assertEquals(2, c.bandwidthMhz)
        assertEquals("openmanet", c.meshId); assertEquals(27, c.txPowerDbm)
        assertEquals(-100, c.meshRssiThresholdDbm); assertFalse(c.meshForwarding)
        assertTrue(c.validate("correct horse").isEmpty(), c.validate("correct horse").toString())
        assertNotNull(c.channelInfo)
    }

    @Test
    fun `validation catches each bad field`() {
        assertTrue(RadioConfig(channel = 47).validate(null).any { "not a 2 MHz" in it })
        assertTrue(RadioConfig(country = "USA").validate(null).any { "two letters" in it })
        assertTrue(RadioConfig(country = "AU").validate(null).any { "US channel plan" in it })
        assertTrue(RadioConfig(meshId = "").validate(null).any { "Mesh ID" in it })
        assertTrue(RadioConfig(meshId = "x".repeat(33)).validate(null).any { "Mesh ID" in it })
        assertTrue(RadioConfig().validate("short").any { "SAE key" in it })
        assertTrue(RadioConfig().validate("x".repeat(64)).any { "SAE key" in it })
        assertTrue(RadioConfig(txPowerDbm = 40).validate(null).any { "TX power" in it })
        assertTrue(RadioConfig(meshRssiThresholdDbm = 0).validate(null).any { "RSSI" in it })
        assertTrue(RadioConfig(beaconIntervalTu = 5).validate(null).any { "Beacon" in it })
    }

    @Test
    fun `a missing key is not an error here but a wrong length is`() {
        assertTrue(RadioConfig().validate(null).isEmpty())
    }

    @Test
    fun `the key can never leak through toString or summary`() {
        val c = RadioConfig()
        assertFalse("key" in c.toString().lowercase())
        assertTrue(c.summary().startsWith("US · ch 46 · 925 MHz · 2 MHz"))
    }
}
