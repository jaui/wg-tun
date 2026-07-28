package com.github.jaui.wgtun.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/**
 * Owns the profile table and the single "which one is active" pointer.
 *
 * The active profile is kept here rather than as an `enabled` column, because only one profile
 * can ever run: `GoBackend` tears down a running tunnel before starting another. A per-row flag
 * would make an impossible state representable.
 */
class ProfileRepository(private val context: Context) {

    private val dao = WgTunDatabase.get(context).profiles()

    private object Keys {
        val activeProfileId = longPreferencesKey("active_profile_id")
        val migrated = booleanPreferencesKey("migrated_to_profiles")
    }

    val profiles: Flow<List<Profile>> = dao.observeAll()

    val activeProfileId: Flow<Long?> = context.dataStore.data.map { it[Keys.activeProfileId] }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activeProfile: Flow<Profile?> = activeProfileId.flatMapLatest { id ->
        if (id == null) dao.observeAll().map { it.firstOrNull() } else dao.observe(id)
    }

    suspend fun currentActive(): Profile? {
        val id = activeProfileId.first()
        return if (id == null) dao.first() else dao.byId(id) ?: dao.first()
    }

    suspend fun setActive(id: Long) {
        context.dataStore.edit { it[Keys.activeProfileId] = id }
    }

    /** Inserts or updates, returning the profile's id. */
    suspend fun save(profile: Profile): Long =
        if (profile.id == 0L) {
            dao.insert(profile).also { setActive(it) }
        } else {
            dao.update(profile)
            profile.id
        }

    suspend fun delete(profile: Profile) {
        dao.delete(profile)
        // Fall back to whatever is left, so the app never points at a deleted row.
        val remaining = dao.first()
        context.dataStore.edit { prefs ->
            if (remaining == null) prefs.remove(Keys.activeProfileId)
            else prefs[Keys.activeProfileId] = remaining.id
        }
    }

    /**
     * Carries the pre-phase-4 single configuration into the profile table, once.
     *
     * Without this, upgrading would silently present an empty app to someone who had a working
     * setup — including a path prefix they may not have written down anywhere else.
     *
     * @return the migrated profile, or null if there was nothing to migrate
     */
    suspend fun migrateLegacySettingsIfNeeded(): Profile? {
        val prefs = context.dataStore.data.first()
        if (prefs[Keys.migrated] == true || dao.count() > 0) {
            context.dataStore.edit { it[Keys.migrated] = true }
            return null
        }

        val legacy = LegacySettings.read(prefs)
        context.dataStore.edit { it[Keys.migrated] = true }
        if (legacy == null) return null

        val id = dao.insert(legacy)
        setActive(id)
        return legacy.copy(id = id)
    }

    /** Creates a starter profile so the UI always has something to show. */
    suspend fun ensureAtLeastOne(): Profile {
        dao.first()?.let { return it }
        val fresh = Profile(name = "Default")
        val id = dao.insert(fresh)
        setActive(id)
        return fresh.copy(id = id)
    }
}
