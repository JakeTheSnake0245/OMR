// SPDX-License-Identifier: GPL-2.0-or-later
//
// batman-adv translation table (translation-table.c, batman-adv 2025.4): which Ethernet clients sit behind which
// originator. Each node announces its table's version (ttvn) and a per-VLAN checksum in every OGM; a node that sees a
// version or checksum it cannot account for asks the originator for the table.
//
//   checksum per entry   crc32c(crc32c(crc32c(0, vid big endian), flags), mac)       (batadv_tt_local_crc, :2509)
//   checksum of a table  XOR of the entry checksums                                   (order independent)
//   local changes        add/remove events, cancelled out when opposite ones meet     (batadv_tt_local_event, :459)
//   commit               once per own OGM: ttvn++ if anything changed; the change set rides along on that OGM and the
//                        next BATADV_TT_OGM_APPEND_MAX (3) ones                       (batadv_tt_local_commit_changes_nolock, :3673)
package com.openmanet.halow.core.batman

import com.openmanet.halow.core.batman.Bat.TtChange
import com.openmanet.halow.core.batman.Bat.TtData
import com.openmanet.halow.core.batman.Bat.TtVlan

object TtCrc {
    /** Checksum of one client entry. */
    fun entry(vid: Int, flags: Int, mac: ByteArray): Int {
        var c = Crc32c.update(0, byteArrayOf((vid shr 8).toByte(), vid.toByte()))
        c = Crc32c.update(c, byteArrayOf(flags.toByte()))
        return Crc32c.update(c, mac)
    }
}

/** A client address within a VLAN (vid 0 is untagged traffic). */
data class ClientKey(val mac: String, val vid: Int = 0)

/** The clients behind this node. */
class LocalTranslationTable {
    private class Client(val mac: ByteArray, val flags: Int, var isNew: Boolean)

    private val clients = LinkedHashMap<ClientKey, Client>()
    private val pending = ArrayList<TtChange>()
    private var appendCount = 0
    private var announcedChanges: List<TtChange> = emptyList()

    /** Translation table version number: incremented once per OGM interval in which the table changed. */
    var ttvn = 0
        private set

    val size: Int get() = clients.size

    @Synchronized fun has(mac: ByteArray, vid: Int = 0) = clients.containsKey(ClientKey(Bat.macString(mac), vid))

    @Synchronized
    fun macs(): List<ByteArray> = clients.values.map { it.mac }

    /** A client appeared (a source address we were asked to send for). Returns true if it was new. */
    @Synchronized
    fun add(mac: ByteArray, vid: Int = 0, flags: Int = 0): Boolean {
        val k = ClientKey(Bat.macString(mac), vid)
        if (clients.containsKey(k)) return false
        clients[k] = Client(mac.copyOf(), flags and Bat.TT_SYNC_MASK, isNew = true)
        event(TtChange(flags and 0xFF, mac.copyOf(), vid))
        return true
    }

    @Synchronized
    fun remove(mac: ByteArray, vid: Int = 0): Boolean {
        val c = clients.remove(ClientKey(Bat.macString(mac), vid)) ?: return false
        event(TtChange(c.flags or Bat.TT_CLIENT_DEL, mac.copyOf(), vid))
        return true
    }

    private fun event(change: TtChange) {
        val existing = pending.indexOfFirst { it.addr.contentEquals(change.addr) && it.vid == change.vid }
        if (existing < 0) {
            pending += change
        } else if (pending[existing].isDel != change.isDel) {
            pending.removeAt(existing) // an add and a remove of the same client cancel out
        } else {
            pending[existing] = change
        }
    }

    /** Once per own OGM, before it is built. */
    @Synchronized
    fun commit() {
        if (pending.isEmpty()) {
            if (appendCount > 0) appendCount-- else announcedChanges = emptyList()
            return
        }
        clients.values.forEach { it.isNew = false }
        ttvn = (ttvn + 1) and 0xFF
        announcedChanges = pending.toList()
        pending.clear()
        appendCount = APPEND_MAX
    }

    /** Checksum of the announced (non-new) entries of one VLAN. */
    @Synchronized
    fun crc(vid: Int = 0): Int =
        clients.entries.filter { it.key.vid == vid && !it.value.isNew }
            .fold(0) { acc, (_, c) -> acc xor TtCrc.entry(vid, c.flags and Bat.TT_SYNC_MASK, c.mac) }

    /** The VLANs with at least one announced entry, with their checksums. */
    @Synchronized
    fun vlans(): List<TtVlan> =
        clients.entries.filter { !it.value.isNew }.map { it.key.vid }.distinct().sorted().map { TtVlan(crc(it), it) }

    /** What goes into every own OGM: the version, the checksums, and the recent changes. */
    @Synchronized
    fun announcement(): TtData = TtData(Bat.TT_OGM_DIFF, ttvn, vlans(), announcedChanges)

    /** The whole table, for answering a request. */
    @Synchronized
    fun fullTable(): List<TtChange> =
        clients.entries.filter { !it.value.isNew }.map { (k, c) -> TtChange(c.flags and Bat.TT_SYNC_MASK, c.mac, k.vid) }

    companion object {
        const val APPEND_MAX = 3 // BATADV_TT_OGM_APPEND_MAX
    }
}

/** What one originator has told us about the clients behind it. */
class RemoteClients {
    private val entries = HashMap<ClientKey, Int>()
    private val vlans = HashSet<Int>()

    val size: Int get() = entries.size

    fun has(key: ClientKey) = entries.containsKey(key)

    fun clientMacs(): List<String> = entries.keys.map { it.mac }

    fun clear() = entries.clear()

    /** Applies add/remove changes (an OGM diff, or the entries of a response). */
    fun apply(changes: List<TtChange>) {
        for (c in changes) {
            val key = ClientKey(Bat.macString(c.addr), c.vid)
            vlans += c.vid
            if (c.isDel) entries.remove(key) else entries[key] = c.flags and Bat.TT_SYNC_MASK
        }
    }

    /** Checksum of this originator's entries in one VLAN, or null if we have never heard of that VLAN. */
    fun crc(vid: Int): Int? {
        if (vid !in vlans) return null
        return entries.entries.filter { it.key.vid == vid }
            .fold(0) { acc, (k, flags) -> acc xor TtCrc.entry(vid, flags, Bat.parseMac(k.mac)) }
    }

    /** batadv_tt_global_check_crc: every announced VLAN matches, and we do not know of VLANs it does not announce. */
    fun matches(announced: List<TtVlan>): Boolean {
        for (v in announced) if (crc(v.vid) != v.crc) return false
        return vlans.size <= announced.size
    }
}
