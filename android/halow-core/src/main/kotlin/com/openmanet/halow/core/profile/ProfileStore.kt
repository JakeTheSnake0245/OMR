// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.profile

/**
 * Saved mesh profiles, the active one, and their SAE passwords. The Android implementation keeps profiles as JSON in
 * app-private storage and passwords in Keystore-backed encrypted preferences; passwords are never part of the profile.
 */
interface MeshProfileStore {
    fun profiles(): List<MeshProfile>
    fun profile(id: String): MeshProfile?

    /** Insert or replace by [MeshProfile.id]. Throws [MeshProfile.Invalid] for a profile that does not resolve. */
    fun save(profile: MeshProfile)

    /** Removes the profile and its password; if it was active, no profile is active afterwards. */
    fun delete(id: String)

    var activeId: String?
    fun password(id: String): String?
    fun setPassword(id: String, password: String?)

    fun active(): MeshProfile? = activeId?.let(::profile)
}

/** For tests and previews. */
class InMemoryProfileStore : MeshProfileStore {
    private val items = LinkedHashMap<String, MeshProfile>()
    private val secrets = HashMap<String, String>()
    override var activeId: String? = null

    override fun profiles() = items.values.toList()
    override fun profile(id: String) = items[id]
    override fun save(profile: MeshProfile) {
        val problems = profile.validate()
        if (problems.isNotEmpty()) throw MeshProfile.Invalid(problems)
        items[profile.id] = profile
        if (activeId == null) activeId = profile.id
    }

    override fun delete(id: String) {
        items.remove(id); secrets.remove(id)
        if (activeId == id) activeId = items.keys.firstOrNull()
    }

    override fun password(id: String) = secrets[id]
    override fun setPassword(id: String, password: String?) { if (password == null) secrets.remove(id) else secrets[id] = password }
}
