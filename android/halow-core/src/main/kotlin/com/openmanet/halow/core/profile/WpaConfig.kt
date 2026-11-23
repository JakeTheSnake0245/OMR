// SPDX-License-Identifier: GPL-2.0-or-later
//
// wpa_supplicant configuration generated from a mesh profile. The option names and the way they map from the profile
// follow how OpenMANET/Morse's netifd script writes them (packages/morse-micro/netifd-morse, morse_overrides.sh,
// mesh branch) and were checked against the parser in the pinned hostap build (wpa_supplicant/config.c).
package com.openmanet.halow.core.profile

object WpaConfig {
    /**
     * @param password SAE password. It ends up in the returned text, so the caller must treat the result as a secret:
     *        write it to an app-private file with owner-only access and delete it once wpa_supplicant has read it.
     * @param driverSocket the bridge address passed to the halow driver (`@name` for an abstract unix socket).
     * @param ctrlInterfaceDir directory for wpa_supplicant's control sockets, or null for none.
     */
    fun generate(r: ResolvedMeshProfile, password: String, driverSocket: String, ctrlInterfaceDir: String? = null): String {
        require(password.isNotEmpty() && password.none { it == '\n' || it == '\r' || it == '\u0000' }) {
            "SAE password is empty or contains line breaks"
        }
        val p = r.profile
        val ch = r.channel
        val out = StringBuilder()
        fun line(s: String) { out.append(s).append('\n') }

        // global section (netifd puts mesh_fwding / max_peer_links / mesh_max_inactivity here, not in the network block)
        line("# generated from mesh profile '${p.name.filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }}'")
        ctrlInterfaceDir?.let { line("ctrl_interface=$it") }
        line("country=${ch.country}")
        line("ap_scan=2")
        line("sae_pwe=${p.saePwe}")
        line("mesh_fwding=${if (p.forwarding) 1 else 0}")
        line("max_peer_links=${p.maxPeerLinks}")
        line("mesh_max_inactivity=${p.peerLinkInactivitySeconds}")
        line("driver_param=sock=$driverSocket")

        line("network={")
        line("\tssid=${quote(p.meshId)}")
        line("\tmode=5")
        line("\tkey_mgmt=SAE")
        line("\tsae_password=${quote(password)}")
        line("\tieee80211w=2")
        line("\tchannel=${ch.channel}")
        line("\top_class=${ch.globalOpClass}")
        line("\tcountry=\"${ch.country}\"")
        line("\ts1g_prim_chwidth=${ch.primBwMhz - 1}") // wpa_supplicant counts 0 = 1 MHz, 1 = 2 MHz
        line("\ts1g_prim_1mhz_chan_index=${ch.prim1MhzIdx}")
        line("\tbeacon_int=${p.beaconIntervalTu}")
        line("\tdtim_period=${p.dtimPeriod}")
        line("\tmesh_rssi_threshold=${p.meshRssiThreshold}")
        // MBCA is always on (a profile cannot turn off TBTT selection), so its settings are always written
        line("\tmbca_config=${p.mbca.config}")
        line("\tmbca_min_beacon_gap_ms=${p.mbca.minBeaconGapMs}")
        line("\tmbca_tbtt_adj_interval_sec=${p.mbca.tbttAdjIntervalSec}")
        line("\tdot11MeshBeaconTimingReportInterval=${p.mbca.beaconTimingReportInterval}")
        line("\tmbss_start_scan_duration_ms=${p.mbca.mbssStartScanDurationMs}")
        if (p.dynamicPeering.enabled) {
            line("\tmesh_dynamic_peering=1")
            line("\tmesh_rssi_margin=${p.dynamicPeering.rssiMargin}")
            line("\tmesh_blacklist_timeout=${p.dynamicPeering.blacklistTimeoutS}")
        }
        line("}")
        return out.toString()
    }

    /** wpa_supplicant string quoting: it takes everything between the first and the last quote verbatim. */
    private fun quote(s: String): String {
        require(s.none { it == '\n' || it == '\r' || it == '\u0000' }) { "line break in a configuration value" }
        return "\"$s\""
    }
}
