// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.profile.Addressing
import com.openmanet.halow.core.profile.BatmanAlgorithm
import com.openmanet.halow.core.profile.DynamicPeering
import com.openmanet.halow.core.profile.ImportException
import com.openmanet.halow.core.profile.InMemoryProfileStore
import com.openmanet.halow.core.profile.MbcaOptions
import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.profile.ProfileJson
import com.openmanet.halow.core.profile.UciImport
import com.openmanet.halow.core.profile.WpaConfig
import com.openmanet.halow.core.s1g.S1gOperation
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshProfileTest {

    // --- resolution -------------------------------------------------------------------------------------------

    @Test
    fun `the HD01 profile resolves to the parameters measured on air`() {
        val r = TestProfiles.hd01().resolve()
        assertEquals(925_000, r.channel.freqKhz)
        assertEquals(2, r.channel.opClass)
        assertEquals(69, r.channel.globalOpClass)
        assertEquals(45, r.channel.primaryChannel)
        assertEquals(0x0000, r.channel.fcBssBwBits)
    }

    @Test
    fun `a second profile on another channel and width is valid and self-consistent`() {
        val r = TestProfiles.fourMhz().resolve()
        val c = r.channel
        assertEquals(922_000, c.freqKhz) // 902 MHz + 0.5 MHz * 40
        assertEquals(3, c.opClass); assertEquals(70, c.globalOpClass)
        assertEquals(42, c.primaryChannel) // 2 MHz primary in the upper half of channel 40
        assertEquals(69, c.primaryGlobalOpClass) // that primary is a 2 MHz channel
        assertEquals(0x1800, c.fcBssBwBits) // 2 MHz primary in a 4 MHz BSS

        val op = S1gOperation.of(c)
        assertEquals(2, op.primBwMhz); assertEquals(4, op.opBwMhz); assertEquals(3, op.opClass)
        assertEquals(42, op.primaryChannel); assertEquals(40, op.centreChannel)

        val conf = WpaConfig.generate(r, TestProfiles.TEST_PASSWORD, "@halow-wpas")
        assertContains(conf, "\tchannel=40\n"); assertContains(conf, "\top_class=70\n")
        assertContains(conf, "\ts1g_prim_chwidth=1\n"); assertContains(conf, "\ts1g_prim_1mhz_chan_index=2\n")
        assertContains(conf, "\tbeacon_int=500\n"); assertContains(conf, "ssid=\"wide-mesh\"")
        assertFalse(conf.contains("openmanet"), "no value of the first network may leak into the second")
        assertFalse(conf.contains("channel=46"))
    }

    @Test
    fun `problems are all reported`() {
        val bad = TestProfiles.hd01().copy(
            name = " ", meshId = "x".repeat(33), country = "USA", beaconIntervalTu = 5, dtimPeriod = 2,
            mbca = MbcaOptions(config = 4), maxPeerLinks = 0, saePwe = 7, txPowerDbm = 99,
            addressing = Addressing.Static("10.41.0", 40, "nope"),
        )
        val errs = bad.validate()
        for (frag in listOf("name", "mesh ID", "country", "beacon interval", "DTIM", "MBCA", "max peer links", "sae_pwe", "TX power", "static address", "prefix", "gateway")) {
            assertTrue(errs.any { it.contains(frag, ignoreCase = true) }, "expected a problem mentioning '$frag' in $errs")
        }
        assertFailsWith<MeshProfile.Invalid> { bad.resolve() }
    }

    @Test
    fun `channel problems name the cause`() {
        fun err(p: MeshProfile) = p.validate().joinToString()
        assertContains(err(TestProfiles.hd01().copy(channel = 45)), "not a valid 2 MHz")
        assertContains(err(TestProfiles.hd01().copy(country = "ZZ")), "no S1G channel plan")
        assertContains(err(TestProfiles.hd01().copy(prim1MhzIdx = 2)), "primary 1 MHz index")
        assertContains(err(TestProfiles.hd01().copy(primBwMhz = 4)), "primary channel width")
        assertTrue(TestProfiles.hd01().copy(country = "us").validate().isEmpty(), "country is case-insensitive")
    }

    // --- supplicant configuration ------------------------------------------------------------------------------

    @Test
    fun `the supplicant configuration is generated from the profile`() {
        val conf = WpaConfig.generate(TestProfiles.hd01().resolve(), TestProfiles.TEST_PASSWORD, "@halow-wpas", "/data/wpas-ctrl")
        val expected = """
            # generated from mesh profile 'HD01 fleet'
            ctrl_interface=/data/wpas-ctrl
            country=US
            ap_scan=2
            sae_pwe=2
            mesh_fwding=0
            max_peer_links=20
            mesh_max_inactivity=300
            driver_param=sock=@halow-wpas
            network={
            	ssid="openmanet"
            	mode=5
            	key_mgmt=SAE
            	sae_password="fixture-password-not-a-real-key"
            	ieee80211w=2
            	channel=46
            	op_class=69
            	country="US"
            	s1g_prim_chwidth=0
            	s1g_prim_1mhz_chan_index=0
            	beacon_int=1000
            	dtim_period=1
            	mesh_rssi_threshold=0
            	mbca_config=1
            	mbca_min_beacon_gap_ms=25
            	mbca_tbtt_adj_interval_sec=60
            	dot11MeshBeaconTimingReportInterval=10
            	mbss_start_scan_duration_ms=2048
            }
        """.trimIndent() + "\n"
        assertEquals(expected, conf)
    }

    @Test
    fun `optional mesh features appear only when enabled`() {
        val p = TestProfiles.hd01().copy(
            mbca = MbcaOptions(config = 1, minBeaconGapMs = 25, tbttAdjIntervalSec = 60),
            dynamicPeering = DynamicPeering(enabled = true, rssiMargin = 8, blacklistTimeoutS = 120),
            forwarding = true, meshRssiThreshold = -80, saePwe = 0,
        )
        val conf = WpaConfig.generate(p.resolve(), "pw", "@s")
        for (l in listOf("mbca_config=1", "mbca_min_beacon_gap_ms=25", "mbca_tbtt_adj_interval_sec=60", "mesh_dynamic_peering=1",
            "mesh_rssi_margin=8", "mesh_blacklist_timeout=120", "mesh_fwding=1", "mesh_rssi_threshold=-80", "sae_pwe=0")) assertContains(conf, l)
        val plain = WpaConfig.generate(TestProfiles.hd01().resolve(), "pw", "@s")
        assertFalse(plain.contains("mesh_dynamic_peering")); assertFalse(plain.contains("mesh_rssi_margin"))
    }

    @Test
    fun `a profile cannot turn off MBCA TBTT selection because the firmware halts without it`() {
        val errs = TestProfiles.hd01().copy(mbca = MbcaOptions(config = 0)).validate()
        assertTrue(errs.any { it.contains("TBTT selection") }, "$errs")
        assertTrue(TestProfiles.hd01().copy(mbca = MbcaOptions(config = 2)).validate().isNotEmpty()) // bit 0 clear
        assertTrue(TestProfiles.hd01().copy(mbca = MbcaOptions(config = 3)).validate().isEmpty())
        assertEquals(1, MeshProfile(name = "n", meshId = "m", country = "US", channel = 46, opBwMhz = 2, primBwMhz = 1, prim1MhzIdx = 0).mbca.config)
    }

    @Test
    fun `an imported node config with MBCA off is corrected with a warning`() {
        val r = UciImport.import(uci.replace("mbca_config='1'", "mbca_config='0'"))
        assertEquals(1, r.profile.mbca.config)
        assertTrue(r.warnings.any { it.contains("TBTT selection") })
    }

    @Test
    fun `passwords with quotes are kept verbatim and with line breaks are refused`() {
        val r = TestProfiles.hd01().resolve()
        assertContains(WpaConfig.generate(r, "pa\"ss'word\\1", "@s"), "sae_password=\"pa\"ss'word\\1\"")
        assertFailsWith<IllegalArgumentException> { WpaConfig.generate(r, "a\nb", "@s") }
        assertFailsWith<IllegalArgumentException> { WpaConfig.generate(r, "", "@s") }
    }

    // --- JSON ------------------------------------------------------------------------------------------------

    @Test
    fun `json export and import round-trip every field`() {
        val full = TestProfiles.fourMhz().copy(
            mbca = MbcaOptions(1, 30, 90, 12, 1024), dynamicPeering = DynamicPeering(true, 9, 99), meshRssiThreshold = -75,
            maxPeerLinks = 12, peerLinkInactivitySeconds = 120, forwarding = true, batmanAlgorithm = BatmanAlgorithm.BATMAN_IV,
            addressing = Addressing.Static("10.41.7.9", 16, "10.41.0.1"), txPowerDbm = 24, saePwe = 1,
        )
        for (p in listOf(TestProfiles.hd01(), full)) {
            val back = ProfileJson.import(ProfileJson.export(p)).profile
            assertEquals(p, back)
        }
    }

    @Test
    fun `the password is exported only on request`() {
        val p = TestProfiles.hd01()
        assertFalse(ProfileJson.export(p).contains(TestProfiles.TEST_PASSWORD))
        assertNull(ProfileJson.import(ProfileJson.export(p)).password)
        val withPw = ProfileJson.import(ProfileJson.export(p, TestProfiles.TEST_PASSWORD))
        assertEquals(TestProfiles.TEST_PASSWORD, withPw.password)
    }

    @Test
    fun `bad json imports are rejected with a reason`() {
        fun msg(s: String) = assertFailsWith<ImportException> { ProfileJson.import(s) }.message!!
        assertContains(msg("{nope"), "not valid JSON")
        assertContains(msg("[1]"), "JSON object")
        assertContains(msg("""{"format":"other","version":1}"""), "not a mesh profile")
        assertContains(msg(ProfileJson.export(TestProfiles.hd01()).replace("\"version\": 1", "\"version\": 99")), "newer")
        assertContains(msg(ProfileJson.export(TestProfiles.hd01()).replace("\"channel\": 46", "\"channel\": 45")), "not valid")
    }

    // --- uci import ---------------------------------------------------------------------------------------------

    private val uci = """
        wireless.radio0=wifi-device
        wireless.radio0.type='mac80211'
        wireless.radio0.band='2g'
        wireless.radio0.channel='7'
        wireless.radio0.country='US'
        wireless.default_radio0=wifi-iface
        wireless.default_radio0.device='radio0'
        wireless.default_radio0.mode='mesh'
        wireless.default_radio0.mesh_id='backhaul-2g'
        wireless.default_radio0.encryption='sae'
        wireless.default_radio0.key='not-this-one'
        wireless.radio1=wifi-device
        wireless.radio1.type='morse'
        wireless.radio1.band='s1g'
        wireless.radio1.hwmode='11ah'
        wireless.radio1.country='US'
        wireless.radio1.channel='46'
        wireless.default_radio1=wifi-iface
        wireless.default_radio1.device='radio1'
        wireless.default_radio1.mode='mesh'
        wireless.default_radio1.mesh_id='openmanet'
        wireless.default_radio1.encryption='sae'
        wireless.default_radio1.key='${TestProfiles.TEST_PASSWORD}'
        wireless.default_radio1.beacon_int='1000'
        wireless.default_radio1.mesh_fwding='0'
        network.bat0=interface
        network.bat0.proto='batadv'
        network.bat0.routing_algo='BATMAN_V'
        mesh11sd.mbca=mesh11sd
        mesh11sd.mbca.mbca_config='1'
        mesh11sd.mbca.mbca_min_beacon_gap_ms='25'
    """.trimIndent()

    @Test
    fun `uci show output of an S1G mesh node becomes a profile`() {
        val r = UciImport.import(uci)
        val p = r.profile
        assertEquals("openmanet", p.meshId); assertEquals("US", p.country)
        assertEquals(46, p.channel); assertEquals(2, p.opBwMhz) // bandwidth inferred from the channel plan
        assertEquals(1, p.primBwMhz); assertEquals(0, p.prim1MhzIdx) // netifd defaults
        assertEquals(1000, p.beaconIntervalTu); assertFalse(p.forwarding)
        assertEquals(BatmanAlgorithm.BATMAN_V, p.batmanAlgorithm)
        assertEquals(1, p.mbca.config); assertEquals(25, p.mbca.minBeaconGapMs)
        assertEquals(TestProfiles.TEST_PASSWORD, r.password) // the S1G interface's key, not the 2.4 GHz one
        assertTrue(r.warnings.any { it.contains("inferred") })
        // the imported profile generates the same configuration as the hand-written fixture would
        assertEquals(TestProfiles.hd01().resolve().channel, p.resolve().channel)
    }

    @Test
    fun `a redacted key is reported, not imported`() {
        val r = UciImport.import(uci.replace(TestProfiles.TEST_PASSWORD, "<redacted>"))
        assertNull(r.password)
        assertTrue(r.warnings.any { it.contains("password") })
    }

    @Test
    fun `explicit bandwidth and primary options win over the defaults`() {
        val r = UciImport.import(
            uci.replace("wireless.radio1.channel='46'", "wireless.radio1.channel='40'") +
                "\nwireless.radio1.s1g_chanbw='4'\nwireless.radio1.s1g_prim_chwidth='2'\nwireless.radio1.s1g_prim_1mhz_chan_index='2'",
        )
        assertEquals(40, r.profile.channel); assertEquals(4, r.profile.opBwMhz)
        assertEquals(2, r.profile.primBwMhz); assertEquals(2, r.profile.prim1MhzIdx)
        assertNotNull(r.profile.resolve())
    }

    @Test
    fun `unusable pastes explain why`() {
        fun msg(s: String) = assertFailsWith<ImportException> { UciImport.import(s) }.message!!
        assertContains(msg("wireless.x=wifi-device"), "no mesh")
        assertContains(msg(uci.lines().filter { !it.startsWith("wireless.radio1") && !it.startsWith("wireless.default_radio1") }.joinToString("\n")), "not an S1G")
        assertContains(msg(uci.replace("encryption='sae'", "encryption='none'")), "only SAE")
        assertContains(msg(uci.replace("channel='46'", "channel='4'")), "not on the US channel plan") // 4 is in no US class
    }

    // --- store ---------------------------------------------------------------------------------------------------

    @Test
    fun `profiles are saved, selected and deleted along with their passwords`() {
        val s = InMemoryProfileStore()
        val a = TestProfiles.hd01(); val b = TestProfiles.fourMhz()
        s.save(a); s.save(b)
        assertEquals(a.id, s.activeId) // the first profile becomes active
        s.setPassword(a.id, "one"); s.setPassword(b.id, "two")
        s.activeId = b.id
        assertEquals(b, s.active())
        assertEquals("two", s.password(s.activeId!!))
        s.delete(b.id)
        assertEquals(a.id, s.activeId); assertNull(s.password(b.id)); assertEquals(listOf(a), s.profiles())
        assertFailsWith<MeshProfile.Invalid> { s.save(a.copy(channel = 3)) }
        assertEquals(a, s.profile(a.id)) // a rejected save changes nothing
    }
}
