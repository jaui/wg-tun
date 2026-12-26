package com.github.jaui.wgtun.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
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
class ProfileRepository(
    private val dao: ProfileDao,
    private val store: DataStore<Preferences>,
) {

    /**
     * The production wiring: the process-wide database and the app's DataStore file.
     *
     * The primary constructor exists so a test can hand in an in-memory database and a
     * throwaway DataStore. Injecting here rather than opening a setter on [WgTunDatabase] keeps
     * the singleton unwritable — a test seam on a `@Volatile` static leaks between tests as
     * soon as one forgets to reset it.
     */
    constructor(context: Context) : this(
        WgTunDatabase.get(context).profiles(),
        context.dataStore,
    )

    private object Keys {
        val activeProfileId = longPreferencesKey("active_profile_id")
        val migrated = booleanPreferencesKey("migrated_to_profiles")
    }

    val profiles: Flow<List<Profile>> = dao.observeAll()

    val activeProfileId: Flow<Long?> = store.data.map { it[Keys.activeProfileId] }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activeProfile: Flow<Profile?> = activeProfileId.flatMapLatest { id ->
        // The same fallback as [currentActive], so what is announced is what would be started.
        dao.observeAll().map { all -> all.firstOrNull { it.id == id } ?: all.firstOrNull() }
    }

    /**
     * One profile, straight from the database.
     *
     * The write paths use this rather than the list the UI is observing: a cached list is only as
     * current as its subscribers, and "delete the profile the user selected" must not depend on
     * whether a composable happens to be collecting.
     */
    suspend fun byId(id: Long): Profile? = dao.byId(id)

    suspend fun currentActive(): Profile? {
        val id = activeProfileId.first()
        return if (id == null) dao.first() else dao.byId(id) ?: dao.first()
    }

    suspend fun setActive(id: Long) {
        store.edit { it[Keys.activeProfileId] = id }
    }

    /**
     * Inserts or updates, returning the profile's id.
     *
     * A new profile only becomes the active one if there is none yet. Adding a profile is not a
     * decision about which one the tile should start — or, worse, about which one is running.
     */
    suspend fun save(profile: Profile): Long {
        if (profile.id != 0L) {
            dao.update(profile)
            return profile.id
        }
        val id = dao.insert(profile)
        val active = activeProfileId.first()
        if (active == null || dao.byId(active) == null) setActive(id)
        return id
    }

    suspend fun delete(profile: Profile) {
        dao.delete(profile)
        if (activeProfileId.first() != profile.id) return
        // Fall back to whatever is left, so the app never points at a deleted row.
        val remaining = dao.first()
        store.edit { prefs ->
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
     * The old values are only marked as done, and removed, once the profile is in the table: a
     * full disk or a killed process then just means trying again on the next start. It used to be
     * the other way round, which is why installs that are marked as migrated without a profile
     * ever having been stored get a second chance here.
     *
     * Removing them matters in its own right. They include the private key, and would otherwise
     * outlive the profile when the user deletes it.
     *
     * @return the migrated profile, or null if there was nothing to migrate
     */
    suspend fun migrateLegacySettingsIfNeeded(): Profile? {
        val prefs = store.data.first()
        val legacy = LegacySettings.read(prefs)
        // An empty table alone proves nothing: the user may have deleted what was migrated.
        val alreadyTaken = dao.count() > 0 ||
            (prefs[Keys.migrated] == true && dao.everInserted() > 0)

        val migrated = legacy?.takeUnless { alreadyTaken }?.let { it.copy(id = dao.insert(it)) }
        migrated?.let { setActive(it.id) }

        if (prefs[Keys.migrated] != true || LegacySettings.isPresent(prefs)) {
            store.edit {
                it[Keys.migrated] = true
                LegacySettings.clear(it)
            }
        }
        return migrated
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
