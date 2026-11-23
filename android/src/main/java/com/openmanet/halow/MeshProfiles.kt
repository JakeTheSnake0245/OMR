// SPDX-License-Identifier: GPL-2.0-or-later

package com.openmanet.halow

import android.content.Context
import android.content.SharedPreferences
import com.openmanet.halow.core.profile.ImportException
import com.openmanet.halow.core.profile.ImportedProfile
import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.profile.MeshProfileStore
import com.openmanet.halow.core.profile.ProfileJson
import com.openmanet.halow.core.profile.UciImport
import com.tailscale.ipn.App
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The saved mesh profiles, the active one, and their SAE passwords.
 *
 * Profiles (everything but the password) are the JSON export format in private preferences.
 * Passwords live only in the app's Keystore-backed encrypted preferences, one entry per profile id,
 * and are read back only to build the supplicant configuration or to be shown in the editor on
 * request.
 */
object HaLowProfiles : MeshProfileStore {
  private const val PREFS = "halow_mesh_profiles"
  private const val KEY_IDS = "ids"
  private const val KEY_ACTIVE = "active"
  private const val PASSWORD_PREFIX = "mesh_password_"

  private lateinit var prefs: SharedPreferences
  private val _profiles = MutableStateFlow<List<MeshProfile>>(emptyList())
  private val _active = MutableStateFlow<String?>(null)

  /** Observed by the profile page. */
  val profilesFlow: StateFlow<List<MeshProfile>> = _profiles
  val activeFlow: StateFlow<String?> = _active

  @Synchronized
  fun init(context: Context) {
    if (::prefs.isInitialized) return
    prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val ids = prefs.getString(KEY_IDS, "")!!.split(',').filter { it.isNotBlank() }
    _profiles.value = ids.mapNotNull { id ->
      val text = prefs.getString("p_$id", null) ?: return@mapNotNull null
      try {
        ProfileJson.import(text).profile
      } catch (e: ImportException) {
        HaLowLog.line("mesh profile $id skipped: ${e.message}")
        null
      }
    }
    _active.value =
        prefs.getString(KEY_ACTIVE, null)?.takeIf { id -> _profiles.value.any { it.id == id } }
  }

  override fun profiles(): List<MeshProfile> = _profiles.value

  override fun profile(id: String): MeshProfile? = _profiles.value.firstOrNull { it.id == id }

  @Synchronized
  override fun save(profile: MeshProfile) {
    val problems = profile.validate()
    if (problems.isNotEmpty()) throw MeshProfile.Invalid(problems)
    val list = _profiles.value.toMutableList()
    val i = list.indexOfFirst { it.id == profile.id }
    if (i >= 0) list[i] = profile else list += profile
    prefs
        .edit()
        .putString("p_${profile.id}", ProfileJson.export(profile))
        .putString(KEY_IDS, list.joinToString(",") { it.id })
        .apply()
    _profiles.value = list
    if (_active.value == null) activeId = profile.id
  }

  @Synchronized
  override fun delete(id: String) {
    val list = _profiles.value.filterNot { it.id == id }
    prefs.edit().remove("p_$id").putString(KEY_IDS, list.joinToString(",") { it.id }).apply()
    runCatching { secrets().edit().remove(PASSWORD_PREFIX + id).commit() }
    _profiles.value = list
    if (_active.value == id) activeId = list.firstOrNull()?.id
  }

  override var activeId: String?
    get() = _active.value
    set(value) {
      _active.value = value
      prefs.edit().putString(KEY_ACTIVE, value).apply()
      // the regulatory country picks the BCF's regulatory data, so it follows the active profile
      active()?.let { HaLow.setCountry(it.country.uppercase()) }
    }

  override fun password(id: String): String? =
      secrets().getString(PASSWORD_PREFIX + id, null)?.takeIf { it.isNotEmpty() }

  override fun setPassword(id: String, password: String?) {
    secrets()
        .edit()
        .apply {
          if (password.isNullOrEmpty()) remove(PASSWORD_PREFIX + id)
          else putString(PASSWORD_PREFIX + id, password)
        }
        .commit()
  }

  private fun secrets(): SharedPreferences = App.get().getEncryptedPrefs()

  /**
   * What an import saved: the new profile, whether it brought a password, and what to tell the
   * user.
   */
  class ImportOutcome(
      val profile: MeshProfile,
      val passwordImported: Boolean,
      val warnings: List<String>,
  )

  /** Saves an imported profile (and its password if it came with one) as a new profile. */
  fun adopt(imported: ImportedProfile): ImportOutcome {
    val p = imported.profile.copy(id = java.util.UUID.randomUUID().toString())
    save(p)
    imported.password?.let { setPassword(p.id, it) }
    return ImportOutcome(p, imported.password != null, imported.warnings)
  }

  /**
   * Detects JSON (an export) versus a pasted `uci show wireless`, imports, and saves the result.
   */
  fun importText(text: String): ImportOutcome {
    val t = text.trim()
    return adopt(if (t.startsWith("{")) ProfileJson.import(t) else UciImport.import(t))
  }
}
