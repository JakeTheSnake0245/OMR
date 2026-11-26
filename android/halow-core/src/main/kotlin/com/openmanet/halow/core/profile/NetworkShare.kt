// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.profile

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Sharing a mesh network as one link, for a QR code: `openroute://join?...` carries what another phone needs to join the
 * same mesh (name, mesh ID, password, country, channel, bandwidth, primary channel). What is specific to one phone, such as
 * its transmit power or a static address, is not shared. The link holds the password, so it is shown only when asked for.
 *
 * Reading a link is reading text from outside: it is checked field by field and ends in a profile that validates, or in a
 * reason it does not.
 */
object NetworkShare {
    const val SCHEME = "openroute"
    const val HOST = "join"
    const val VERSION = 1

    /** The network most people here join: the OpenMANET fleet's US channel 46 at 2 MHz. */
    fun usPreset(): MeshProfile = MeshProfile(
        name = "OpenMANET (US)", meshId = "openmanet", country = "US",
        channel = 46, opBwMhz = 2, primBwMhz = 1, prim1MhzIdx = 0, meshRssiThreshold = -100,
    )

    fun encode(p: MeshProfile, password: String): String {
        val q = linkedMapOf(
            "v" to VERSION.toString(), "n" to p.name, "m" to p.meshId, "c" to p.country.uppercase(),
            "ch" to p.channel.toString(), "bw" to p.opBwMhz.toString(), "pb" to p.primBwMhz.toString(), "pi" to p.prim1MhzIdx.toString(),
            "pw" to password,
        )
        if (p.meshRssiThreshold != 0) q["rssi"] = p.meshRssiThreshold.toString()
        return "$SCHEME://$HOST?" + q.entries.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }
    }

    sealed interface Result {
        /** A network to join: the profile (not yet saved) and its password. */
        class Network(val profile: MeshProfile, val password: String) : Result

        /** Some other text or link: nothing to do with this app. */
        object NotOurs : Result

        /** One of our links, but not usable: [reason] says why, in words a person can act on. */
        class Invalid(val reason: String) : Result
    }

    fun decode(text: String): Result {
        val t = text.trim()
        val prefix = "$SCHEME://$HOST?"
        if (!t.startsWith(prefix, ignoreCase = true)) return Result.NotOurs
        if (t.length > MAX_LENGTH) return Result.Invalid("This link is too long to be a network.")
        val q = HashMap<String, String>()
        for (part in t.substring(prefix.length).split('&')) {
            if (part.isEmpty()) continue
            val i = part.indexOf('=')
            if (i <= 0) return Result.Invalid("This link is damaged.")
            val k = part.substring(0, i)
            val v = try { URLDecoder.decode(part.substring(i + 1), "UTF-8") } catch (_: IllegalArgumentException) { return Result.Invalid("This link is damaged.") }
            if (q.put(k, v) != null) return Result.Invalid("This link is damaged.")
        }
        val version = q["v"]?.toIntOrNull() ?: return Result.Invalid("This link has no version.")
        if (version > VERSION) return Result.Invalid("This link needs a newer version of the app.")
        fun int(key: String): Int? = q[key]?.toIntOrNull()
        val name = q["n"]?.takeIf { it.isNotBlank() } ?: q["m"] ?: return Result.Invalid("This link has no network name.")
        val meshId = q["m"] ?: return Result.Invalid("This link has no network name.")
        val pw = q["pw"] ?: return Result.Invalid("This link has no password.")
        if (pw.length !in 8..63) return Result.Invalid("The password in this link is not usable (8 to 63 characters).")
        val profile = MeshProfile(
            name = name, meshId = meshId, country = q["c"]?.uppercase() ?: return Result.Invalid("This link has no country."),
            channel = int("ch") ?: return Result.Invalid("This link has no channel."),
            opBwMhz = int("bw") ?: return Result.Invalid("This link has no bandwidth."),
            primBwMhz = int("pb") ?: 1, prim1MhzIdx = int("pi") ?: 0,
            meshRssiThreshold = int("rssi") ?: 0,
        )
        val problems = profile.validate()
        if (problems.isNotEmpty()) return Result.Invalid("This network cannot be used: ${problems.first()}.")
        return Result.Network(profile, pw)
    }

    /** A network link is a few hundred characters; this keeps junk from being parsed at all. */
    const val MAX_LENGTH = 1024
}
