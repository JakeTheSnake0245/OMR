// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.net

import java.time.Instant

/**
 * Just enough Cursor-on-Target to recognise and describe what TAK clients send on the mesh (situational awareness is
 * a UDP multicast of CoT XML) and to build a minimal test message. Not an XML parser: it reads the attributes the
 * display needs from the first event, and refuses anything that is not a CoT event.
 */
object Cot {
    const val SA_GROUP = "239.2.3.1"
    const val SA_PORT = 6969

    /** TAK's default chat group (224.10.10.1:17012). */
    const val CHAT_GROUP = "224.10.10.1"
    const val CHAT_PORT = 17012

    /** The multicast groups ATAK uses out of the box; the phone joins them on the mesh for its apps. */
    val DEFAULT_GROUPS = listOf(SA_GROUP, CHAT_GROUP)

    class Event(val uid: String, val type: String, val callsign: String?, val lat: Double?, val lon: Double?)

    private val EVENT = Regex("<event\\b[^>]*>")

    private fun attr(tag: String, name: String): String? =
        Regex("\\b$name=\"([^\"]*)\"").find(tag)?.groupValues?.get(1)

    fun parse(data: ByteArray): Event? {
        val xml = String(data, Charsets.UTF_8)
        val ev = EVENT.find(xml)?.value ?: return null
        val uid = attr(ev, "uid") ?: return null
        val type = attr(ev, "type") ?: return null
        val contact = Regex("<contact\\b[^>]*>").find(xml)?.value
        val point = Regex("<point\\b[^>]*>").find(xml)?.value
        return Event(
            uid = uid.take(MAX_FIELD), type = type.take(MAX_FIELD),
            callsign = contact?.let { attr(it, "callsign") }?.take(MAX_FIELD),
            lat = point?.let { attr(it, "lat") }?.toDoubleOrNull(),
            lon = point?.let { attr(it, "lon") }?.toDoubleOrNull(),
        )
    }

    /**
     * The TAK connectivity probe ("t-x-c-t"): clients treat it as a keepalive and show nothing on the map, which makes
     * it the safe thing to send down a live TAK network to see whether traffic arrives.
     */
    fun ping(uid: String, now: Instant = Instant.now(), staleSeconds: Long = 20): ByteArray {
        val t = now.truncatedTo(java.time.temporal.ChronoUnit.MILLIS) // TAK clients read milliseconds, no finer
        return ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<event version=\"2.0\" uid=\"$uid\" type=\"t-x-c-t\" how=\"m-g\" time=\"$t\" start=\"$t\" " +
                "stale=\"${t.plusSeconds(staleSeconds)}\"><point lat=\"0.0\" lon=\"0.0\" hae=\"9999999.0\" ce=\"9999999.0\" le=\"9999999.0\"/><detail/></event>")
            .toByteArray()
    }

    private const val MAX_FIELD = 64
}
