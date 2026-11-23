// SPDX-License-Identifier: GPL-2.0-or-later
//
// Moving mesh profiles in and out: JSON export/import, and building a profile from the output of `uci show wireless`
// (plus, if pasted, the `mesh11sd` and `network` sections) taken from a node that already runs the network.
package com.openmanet.halow.core.profile

import com.openmanet.halow.core.s1g.S1gPlan

/** What an import produced. [password] is set only when the source carried one. */
class ImportedProfile(val profile: MeshProfile, val password: String?, val warnings: List<String>)

class ImportException(message: String) : Exception(message)

object ProfileJson {
    const val FORMAT = "openmanet-route-mesh-profile"
    const val VERSION = 1

    /** The SAE password is exported only when [includePassword] is given: exports are meant to be shareable. */
    fun export(p: MeshProfile, includePassword: String? = null): String {
        val m = linkedMapOf<String, Any?>(
            "format" to FORMAT, "version" to VERSION,
            "id" to p.id, "name" to p.name, "meshId" to p.meshId, "country" to p.country,
            "channel" to p.channel, "opBwMhz" to p.opBwMhz, "primBwMhz" to p.primBwMhz, "prim1MhzIdx" to p.prim1MhzIdx,
            "beaconIntervalTu" to p.beaconIntervalTu, "dtimPeriod" to p.dtimPeriod,
            "mbca" to linkedMapOf(
                "config" to p.mbca.config, "minBeaconGapMs" to p.mbca.minBeaconGapMs,
                "tbttAdjIntervalSec" to p.mbca.tbttAdjIntervalSec,
                "beaconTimingReportInterval" to p.mbca.beaconTimingReportInterval,
                "mbssStartScanDurationMs" to p.mbca.mbssStartScanDurationMs,
            ),
            "dynamicPeering" to linkedMapOf(
                "enabled" to p.dynamicPeering.enabled, "rssiMargin" to p.dynamicPeering.rssiMargin,
                "blacklistTimeoutS" to p.dynamicPeering.blacklistTimeoutS,
            ),
            "meshRssiThreshold" to p.meshRssiThreshold, "maxPeerLinks" to p.maxPeerLinks,
            "peerLinkInactivitySeconds" to p.peerLinkInactivitySeconds, "forwarding" to p.forwarding,
            "batmanAlgorithm" to p.batmanAlgorithm.name,
            "addressing" to when (val a = p.addressing) {
                Addressing.Dhcp -> linkedMapOf("mode" to "dhcp")
                is Addressing.Static -> linkedMapOf("mode" to "static", "address" to a.address, "prefixLength" to a.prefixLength, "gateway" to a.gateway)
            },
            "txPowerDbm" to p.txPowerDbm, "saePwe" to p.saePwe,
        )
        if (includePassword != null) m["password"] = includePassword
        return MiniJson.write(m, indent = 2)
    }

    fun import(text: String): ImportedProfile {
        val root = try { MiniJson.parse(text) } catch (e: MiniJson.ParseException) { throw ImportException("not valid JSON: ${e.message}") }
        val m = root as? Map<*, *> ?: throw ImportException("expected a JSON object")
        if (m["format"] != FORMAT) throw ImportException("not a mesh profile export")
        val version = (m["version"] as? Long)?.toInt() ?: throw ImportException("missing version")
        if (version > VERSION) throw ImportException("profile version $version is newer than this app understands")
        fun str(k: String) = m[k] as? String ?: throw ImportException("missing '$k'")
        fun int(k: String, d: Int? = null) = (m[k] as? Long)?.toInt() ?: d ?: throw ImportException("missing '$k'")
        fun sub(k: String) = m[k] as? Map<*, *>
        fun Map<*, *>.i(k: String, d: Int) = (this[k] as? Long)?.toInt() ?: d
        val mbca = sub("mbca")?.let {
            val d = MbcaOptions()
            MbcaOptions(it.i("config", d.config), it.i("minBeaconGapMs", d.minBeaconGapMs), it.i("tbttAdjIntervalSec", d.tbttAdjIntervalSec),
                it.i("beaconTimingReportInterval", d.beaconTimingReportInterval), it.i("mbssStartScanDurationMs", d.mbssStartScanDurationMs))
        } ?: MbcaOptions()
        val dp = sub("dynamicPeering")?.let {
            val d = DynamicPeering()
            DynamicPeering(it["enabled"] as? Boolean ?: d.enabled, it.i("rssiMargin", d.rssiMargin), it.i("blacklistTimeoutS", d.blacklistTimeoutS))
        } ?: DynamicPeering()
        val addressing = sub("addressing")?.let { a ->
            when (a["mode"]) {
                "static" -> Addressing.Static(a["address"] as? String ?: throw ImportException("static addressing needs an address"), a.i("prefixLength", 16), a["gateway"] as? String)
                else -> Addressing.Dhcp
            }
        } ?: Addressing.Dhcp
        val d = MeshProfile(name = "", meshId = "", country = "", channel = 0, opBwMhz = 0, primBwMhz = 0, prim1MhzIdx = 0)
        val p = MeshProfile(
            id = m["id"] as? String ?: java.util.UUID.randomUUID().toString(),
            name = str("name"), meshId = str("meshId"), country = str("country"),
            channel = int("channel"), opBwMhz = int("opBwMhz"), primBwMhz = int("primBwMhz"), prim1MhzIdx = int("prim1MhzIdx"),
            beaconIntervalTu = int("beaconIntervalTu", d.beaconIntervalTu), dtimPeriod = int("dtimPeriod", d.dtimPeriod),
            mbca = mbca, dynamicPeering = dp,
            meshRssiThreshold = int("meshRssiThreshold", d.meshRssiThreshold), maxPeerLinks = int("maxPeerLinks", d.maxPeerLinks),
            peerLinkInactivitySeconds = int("peerLinkInactivitySeconds", d.peerLinkInactivitySeconds),
            forwarding = m["forwarding"] as? Boolean ?: d.forwarding,
            batmanAlgorithm = (m["batmanAlgorithm"] as? String)?.let { a -> BatmanAlgorithm.entries.firstOrNull { it.name == a } ?: throw ImportException("unknown batman algorithm '$a'") } ?: d.batmanAlgorithm,
            addressing = addressing, txPowerDbm = (m["txPowerDbm"] as? Long)?.toInt(), saePwe = int("saePwe", d.saePwe),
        )
        val problems = p.validate()
        if (problems.isNotEmpty()) throw ImportException("profile is not valid: ${problems.joinToString("; ")}")
        return ImportedProfile(p, m["password"] as? String, emptyList())
    }
}

object UciImport {
    /**
     * Build a profile from `uci show wireless` output (the `mesh11sd` and `network` sections are used too when pasted).
     * Picks the S1G mesh interface; everything it could not read from the paste keeps the profile default and is
     * reported in the warnings.
     */
    fun import(text: String, nameHint: String? = null): ImportedProfile {
        val sections = LinkedHashMap<String, MutableMap<String, String>>() // "config.section" -> options
        val types = HashMap<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq < 0) continue
            val key = line.substring(0, eq)
            val value = unquote(line.substring(eq + 1))
            val parts = key.split('.', limit = 3)
            if (parts.size == 2) { types["${parts[0]}.${parts[1]}"] = value; sections.getOrPut("${parts[0]}.${parts[1]}") { LinkedHashMap() }; continue }
            if (parts.size == 3) sections.getOrPut("${parts[0]}.${parts[1]}") { LinkedHashMap() }[parts[2]] = value
        }
        val warnings = ArrayList<String>()

        val wireless = sections.filterKeys { it.startsWith("wireless.") }
        val devices = wireless.filterKeys { types[it] == "wifi-device" }
        val s1gMeshIfaces = wireless.filter { (k, o) ->
            types[k] == "wifi-iface" && o["mode"] == "mesh" && devices["wireless.${o["device"]}"]?.let(::isS1g) == true
        }
        if (s1gMeshIfaces.isEmpty()) {
            val anyMesh = wireless.any { (k, o) -> types[k] == "wifi-iface" && o["mode"] == "mesh" }
            throw ImportException(
                if (anyMesh) "found a mesh interface, but its radio is not an S1G (HaLow) radio" else "no mesh wifi-iface found in the pasted output",
            )
        }
        if (s1gMeshIfaces.size > 1) warnings += "more than one S1G mesh interface found; using the first"
        val (ifaceKey, iface) = s1gMeshIfaces.entries.first()
        val dev = devices["wireless.${iface["device"]}"]!!

        val meshId = iface["mesh_id"] ?: iface["ssid"] ?: throw ImportException("the mesh interface has no mesh_id")
        val enc = iface["encryption"] ?: "none"
        if (!enc.startsWith("sae")) throw ImportException("mesh encryption is '$enc'; only SAE meshes are supported")
        val password = iface["key"]?.takeIf { it.isNotBlank() && !it.contains("redacted", ignoreCase = true) && it != "<redacted>" }
        if (password == null) warnings += "no usable SAE key in the paste (redacted?): enter the password"

        val country = (dev["country"] ?: iface["country"])?.uppercase() ?: throw ImportException("no country on the radio")
        if (!S1gPlan.isSupported(country)) throw ImportException("country '$country' has no S1G channel plan in this build yet")
        val channel = dev["channel"]?.toIntOrNull() ?: throw ImportException("the radio has no numeric channel")

        // operating bandwidth: explicit option, else from the operating class, else from which class holds the channel
        val explicitBw = (dev["s1g_chanbw"] ?: dev["chanbw"])?.toIntOrNull()
        val byClass = dev["op_class"]?.toIntOrNull()?.let { S1gPlan.resolveClass(it, country, channel)?.widthMhz }
        val candidates = S1gPlan.widths(country).filter { w -> S1gPlan.channels(country, w).contains(channel) }
        val opBw = explicitBw ?: byClass ?: candidates.singleOrNull()
            ?: throw ImportException("channel $channel is not on the $country channel plan, or is ambiguous: set the bandwidth explicitly")
        if (explicitBw == null && byClass == null) warnings += "bandwidth ${opBw} MHz inferred from channel $channel"

        // netifd: default primary width is 2 MHz only for 4/8 MHz channels, index "auto" = (bw - 1) / 2
        val primBw = dev["s1g_prim_chwidth"]?.toIntOrNull() ?: if (opBw == 4 || opBw == 8) 2 else 1
        val primIdx = dev["s1g_prim_1mhz_chan_index"]?.let { if (it == "auto") null else it.toIntOrNull() } ?: ((opBw - 1) / 2)

        val mesh11sd = sections.filterKeys { it.startsWith("mesh11sd.") }
        fun mesh11(opt: String) = mesh11sd.values.firstNotNullOfOrNull { it[opt] }
        val d = MbcaOptions()
        val mbcaConfig = (mesh11("mbca_config")?.toIntOrNull() ?: d.config).let {
            if (it in 0..3 && it and 1 == 0) {
                warnings += "mbca_config $it has TBTT selection off; this radio cannot beacon a mesh that way, using ${it or 1}"
                it or 1
            } else it
        }
        val mbca = MbcaOptions(
            config = mbcaConfig,
            minBeaconGapMs = mesh11("mbca_min_beacon_gap_ms")?.toIntOrNull() ?: d.minBeaconGapMs,
            tbttAdjIntervalSec = mesh11("mbca_tbtt_adj_interval_sec")?.toIntOrNull() ?: d.tbttAdjIntervalSec,
            beaconTimingReportInterval = mesh11("mesh_beacon_timing_report_int")?.toIntOrNull() ?: d.beaconTimingReportInterval,
            mbssStartScanDurationMs = mesh11("mbss_start_scan_duration_ms")?.toIntOrNull() ?: d.mbssStartScanDurationMs,
        )
        val algo = sections.entries.firstOrNull { it.key.startsWith("network.") && it.value["routing_algo"] != null }?.value?.get("routing_algo")
        val batman = BatmanAlgorithm.entries.firstOrNull { it.name == algo } ?: BatmanAlgorithm.BATMAN_V.also {
            if (algo != null) warnings += "unknown batman-adv algorithm '$algo', using $it" else warnings += "no routing_algo in the paste: assuming $it"
        }
        val fwd = (iface["mesh_fwding"] ?: mesh11("mesh_fwding"))?.let { it == "1" }
        val base = MeshProfile(name = "", meshId = "", country = "", channel = 0, opBwMhz = 0, primBwMhz = 0, prim1MhzIdx = 0)
        val profile = MeshProfile(
            name = nameHint?.takeIf { it.isNotBlank() } ?: "$meshId (${ifaceKey.substringAfter('.')})",
            meshId = meshId, country = country, channel = channel, opBwMhz = opBw, primBwMhz = primBw, prim1MhzIdx = primIdx,
            beaconIntervalTu = iface["beacon_int"]?.toIntOrNull() ?: base.beaconIntervalTu,
            mbca = mbca,
            meshRssiThreshold = (iface["mesh_rssi_threshold"] ?: mesh11("mesh_rssi_threshold"))?.toIntOrNull() ?: base.meshRssiThreshold,
            maxPeerLinks = (iface["mesh_max_peer_links"] ?: mesh11("mesh_max_peer_links"))?.toIntOrNull() ?: base.maxPeerLinks,
            forwarding = fwd ?: base.forwarding,
            batmanAlgorithm = batman,
        )
        val problems = profile.validate()
        if (problems.isNotEmpty()) throw ImportException("the pasted configuration does not describe a valid profile: ${problems.joinToString("; ")}")
        return ImportedProfile(profile, password, warnings)
    }

    private fun isS1g(dev: Map<String, String>) =
        dev["band"] == "s1g" || dev["hwmode"] == "11ah" || dev["type"] == "morse"

    /** Strips uci's single quotes; a list value ('a' 'b') is joined with spaces. */
    private fun unquote(v: String): String {
        val t = v.trim()
        if (!t.startsWith("'")) return t
        return Regex("'([^']*)'").findAll(t).joinToString(" ") { it.groupValues[1] }
    }
}
