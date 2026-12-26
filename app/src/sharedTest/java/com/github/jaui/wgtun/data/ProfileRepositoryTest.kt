package com.github.jaui.wgtun.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

/**
 * Covers the "which profile is active" pointer and the one-shot migration out of DataStore.
 *
 * Lives in src/sharedTest, so the same tests run on the JVM under Robolectric
 * (`:app:testDebugUnitTest`) and on a device (`:app:connectedDebugAndroidTest`) — Room needs a
 * real SQLite either way, and both environments supply one.
 *
 * Both the database and the DataStore are created per test. Reaching for the app's real
 * singletons would make these tests depend on each other's leftovers, which is exactly the kind
 * of failure that only shows up when the order changes.
 */
@RunWith(AndroidJUnit4::class)
class ProfileRepositoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: WgTunDatabase
    private lateinit var store: DataStore<Preferences>
    private lateinit var repository: ProfileRepository
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private companion object {
        val ACTIVE_PROFILE_ID = longPreferencesKey("active_profile_id")
        val MIGRATED = booleanPreferencesKey("migrated_to_profiles")

        // The pre-phase-4 keys, spelled out rather than reached for through LegacySettings:
        // a test that shares the constant it is checking cannot catch a rename.
        val LEGACY_SERVER_URL = stringPreferencesKey("server_url")
        val LEGACY_PATH_PREFIX = stringPreferencesKey("path_prefix")
        val LEGACY_LOCAL_PORT = intPreferencesKey("local_port")
        val LEGACY_WG_CONFIG = stringPreferencesKey("wg_config")
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            WgTunDatabase::class.java,
        ).build()
        store = PreferenceDataStoreFactory.create(scope = storeScope) {
            File(tmp.newFolder(), "test.preferences_pb")
        }
        repository = ProfileRepository(db.profiles(), store)
    }

    @After
    fun tearDown() {
        db.close()
        storeScope.cancel()
    }

    private suspend fun insert(name: String): Profile {
        val profile = Profile(name = name, serverUrl = "wss://$name.test:443")
        return profile.copy(id = db.profiles().insert(profile))
    }

    private suspend fun activeId(): Long? = store.data.first()[ACTIVE_PROFILE_ID]

    // -- the active pointer -------------------------------------------------------------

    @Test
    fun anUnsetPointerFallsBackToTheFirstProfile() = runTest {
        insert("Beta")
        val alpha = insert("Alpha")

        assertNull("nothing should have set a pointer", activeId())
        // "first" is the list order the switcher shows, which sorts by name.
        assertEquals(alpha.id, repository.currentActive()?.id)
    }

    @Test
    fun aPointerAtAVanishedRowFallsBackInsteadOfReturningNothing() = runTest {
        val alpha = insert("Alpha")
        repository.setActive(9_999L)

        // The row is gone but the pointer survived -- the app must still start something.
        assertEquals(alpha.id, repository.currentActive()?.id)
    }

    @Test
    fun currentActiveIsNullWhenThereIsNoProfileAtAll() = runTest {
        assertNull(repository.currentActive())
    }

    @Test
    fun savingANewProfileMakesItActiveAndUpdatingLeavesTheIdAlone() = runTest {
        val id = repository.save(Profile(name = "Fresh", serverUrl = "wss://a.test:443"))
        assertEquals(id, activeId())

        val again = repository.save(Profile(id = id, name = "Renamed", serverUrl = "wss://a.test:443"))
        assertEquals(id, again)
        assertEquals("Renamed", repository.currentActive()?.name)
    }

    @Test
    fun deletingTheActiveProfilePointsAtWhatIsLeft() = runTest {
        val alpha = insert("Alpha")
        val beta = insert("Beta")
        repository.setActive(beta.id)

        repository.delete(beta)

        assertEquals(alpha.id, activeId())
        assertEquals(alpha.id, repository.currentActive()?.id)
    }

    @Test
    fun deletingTheLastProfileLeavesNoDanglingPointer() = runTest {
        val only = insert("Only")
        repository.setActive(only.id)

        repository.delete(only)

        assertNull("a pointer into nothing would outlive the row", activeId())
        assertNull(repository.currentActive())
    }

    @Test
    fun ensureAtLeastOneCreatesAStarterProfileOnceAndThenKeepsIt() = runTest {
        val created = repository.ensureAtLeastOne()
        assertEquals("Default", created.name)
        assertEquals(created.id, activeId())

        val second = repository.ensureAtLeastOne()
        assertEquals(created.id, second.id)
        assertEquals(1, db.profiles().count())
    }

    // -- the one-shot legacy migration --------------------------------------------------

    @Test
    fun anEmptyStoreMigratesToNothingButIsStillMarkedDone() = runTest {
        assertNull(repository.migrateLegacySettingsIfNeeded())

        assertEquals(0, db.profiles().count())
        // Marking it done regardless is what stops the check from running on every launch.
        assertEquals(true, store.data.first()[MIGRATED])
    }

    @Test
    fun aLegacySetupBecomesExactlyOneActiveProfile() = runTest {
        store.edit {
            it[LEGACY_SERVER_URL] = "wss://old.example.test:443"
            it[LEGACY_PATH_PREFIX] = "s3cret"
            it[LEGACY_LOCAL_PORT] = 51999
            it[LEGACY_WG_CONFIG] = "[Interface]\nPrivateKey = x\n"
        }

        val migrated = repository.migrateLegacySettingsIfNeeded()

        assertNotNull("a configured install must not come up empty", migrated)
        assertEquals(1, db.profiles().count())
        assertEquals("wss://old.example.test:443", migrated!!.serverUrl)
        assertEquals("s3cret", migrated.pathPrefix)
        assertEquals(51999, migrated.localPort)
        // The old build had no certificate verification; turning it on here would silently
        // break a working setup.
        assertEquals(false, migrated.tlsVerify)
        assertEquals(migrated.id, activeId())
    }

    @Test
    fun theMigrationDoesNotRunASecondTime() = runTest {
        store.edit { it[LEGACY_SERVER_URL] = "wss://old.example.test:443" }
        val first = repository.migrateLegacySettingsIfNeeded()
        assertNotNull(first)

        // Delete the result and ask again: the flag, not the table, is what stops it.
        repository.delete(first!!)
        assertNull(repository.migrateLegacySettingsIfNeeded())
        assertEquals(0, db.profiles().count())
    }

    @Test
    fun aProfileWithTheSameContentSuppressesTheMigration() = runTest {
        // Stored, but the app was killed before that could be noted.
        val first = repository.save(Profile(name = "Mine", serverUrl = "wss://old.example.test:443"))
        store.edit { it[LEGACY_SERVER_URL] = "wss://old.example.test:443" }

        assertNull(repository.migrateLegacySettingsIfNeeded())

        assertEquals("the legacy keys must not be imported on top", 1, db.profiles().count())
        assertEquals(true, store.data.first()[MIGRATED])
        assertNull(store.data.first()[LEGACY_SERVER_URL])
        assertEquals(first, activeId())
    }

    @Test
    fun oldSettingsThatAreInNoProfileAreKeptNextToWhatIsThere() = runTest {
        // The migration failed back then but was marked as done, and the user went on without it.
        val own = repository.save(Profile(name = "Mine", serverUrl = "wss://new.example.test:443"))
        store.edit {
            it[MIGRATED] = true
            it[LEGACY_SERVER_URL] = "wss://old.example.test:443"
            it[LEGACY_PATH_PREFIX] = "s3cret"
        }

        assertEquals("s3cret", repository.migrateLegacySettingsIfNeeded()?.pathPrefix)
        assertEquals(2, db.profiles().count())
        assertEquals("the tile would start another one", own, activeId())
        assertNull(store.data.first()[LEGACY_PATH_PREFIX])

        assertNull(repository.migrateLegacySettingsIfNeeded())
        assertEquals("once is enough", 2, db.profiles().count())
    }

    @Test
    fun theSameServerWithAnotherKeyIsNotTheSame() = runTest {
        repository.save(Profile(name = "Mine", serverUrl = "wss://old.example.test:443"))
        store.edit {
            it[LEGACY_SERVER_URL] = "wss://old.example.test:443"
            it[LEGACY_WG_CONFIG] = "[Interface]\nPrivateKey = x\n"
        }

        assertEquals(
            "[Interface]\nPrivateKey = x\n",
            repository.migrateLegacySettingsIfNeeded()?.wgConfigOriginal,
        )
    }

    @Test
    fun aDeletedMigrationDoesNotComeBackNextToOtherProfiles() = runTest {
        val imported = insert("Imported")
        insert("Mine")
        repository.delete(imported)
        store.edit {
            it[MIGRATED] = true
            it[LEGACY_WG_CONFIG] = "[Interface]\nPrivateKey = x\n"
        }

        assertNull(repository.migrateLegacySettingsIfNeeded())
        assertEquals(1, db.profiles().count())
        assertNull(store.data.first()[LEGACY_WG_CONFIG])
    }

    @Test
    fun anUntouchedInstallDoesNotGetAMeaninglessEmptyProfile() = runTest {
        // Keys present but empty is what an install that was opened and never configured looks
        // like; importing that would put a blank profile in front of a first-time user.
        store.edit {
            it[LEGACY_SERVER_URL] = ""
            it[LEGACY_WG_CONFIG] = ""
        }

        assertNull(repository.migrateLegacySettingsIfNeeded())
        assertEquals(0, db.profiles().count())
    }

    @Test
    fun theOldKeysAreGoneOnceTheProfileIsStored() = runTest {
        // They hold the private key, and would otherwise outlive a profile the user deletes.
        store.edit {
            it[LEGACY_SERVER_URL] = "wss://old.example.test:443"
            it[LEGACY_WG_CONFIG] = "[Interface]\nPrivateKey = x\n"
        }

        assertNotNull(repository.migrateLegacySettingsIfNeeded())

        assertEquals(
            setOf<Preferences.Key<*>>(MIGRATED, ACTIVE_PROFILE_ID),
            store.data.first().asMap().keys,
        )
    }

    @Test
    fun leftoversOfAnEarlierMigrationAreClearedWithoutBringingAnythingBack() = runTest {
        // An install that migrated long ago and has deleted the result since.
        repository.delete(insert("Imported"))
        store.edit {
            it[MIGRATED] = true
            it[LEGACY_WG_CONFIG] = "[Interface]\nPrivateKey = x\n"
        }

        assertNull(repository.migrateLegacySettingsIfNeeded())

        assertEquals("a deleted profile came back", 0, db.profiles().count())
        assertNull(store.data.first()[LEGACY_WG_CONFIG])
    }

    @Test
    fun aMigrationThatFailsIsTriedAgain() = runTest {
        store.edit { it[LEGACY_SERVER_URL] = "wss://old.example.test:443" }
        val full = object : ProfileDao by db.profiles() {
            override suspend fun insert(profile: Profile): Long = error("disk full")
        }

        val failure = runCatching {
            ProfileRepository(full, store).migrateLegacySettingsIfNeeded()
        }
        assertEquals("disk full", failure.exceptionOrNull()?.message)

        val migrated = repository.migrateLegacySettingsIfNeeded()
        assertEquals("wss://old.example.test:443", migrated?.serverUrl)
    }

    @Test
    fun anInstallThatLostItsMigrationGetsItBack() = runTest {
        // What the old order left behind: marked as done, but nothing was ever stored.
        store.edit {
            it[MIGRATED] = true
            it[LEGACY_SERVER_URL] = "wss://old.example.test:443"
        }

        assertEquals(
            "wss://old.example.test:443",
            repository.migrateLegacySettingsIfNeeded()?.serverUrl,
        )
        assertEquals(1, db.profiles().count())
    }

    // -- adding and removing around the active one ------------------------------------------

    @Test
    fun anotherNewProfileDoesNotTakeOverThePointer() = runTest {
        val first = repository.save(Profile(name = "First"))
        repository.save(Profile(name = "Second"))
        assertEquals(first, activeId())
    }

    @Test
    fun aNewProfileReplacesAPointerIntoNothing() = runTest {
        repository.setActive(9_999L)
        val id = repository.save(Profile(name = "First"))
        assertEquals(id, activeId())
    }

    @Test
    fun deletingAnotherProfileLeavesThePointerAlone() = runTest {
        val alpha = insert("Alpha")
        insert("Beta")
        val gamma = insert("Gamma")
        repository.setActive(gamma.id)

        repository.delete(alpha)

        assertEquals(gamma.id, activeId())
    }

    @Test
    fun theObservedActiveProfileIsTheOneThatWouldBeStarted() = runTest {
        val alpha = insert("Alpha")
        assertEquals(alpha.id, repository.activeProfile.first()?.id)

        repository.setActive(9_999L)
        assertEquals(repository.currentActive()?.id, repository.activeProfile.first()?.id)
        assertEquals(alpha.id, repository.activeProfile.first()?.id)
    }

    @Test
    fun aStoredProfileKeepsItsCertificateSetting() = runTest {
        // Verification is on for profiles created from now on. One that was stored with it off
        // may well talk to a server with a self-signed certificate and has to go on working.
        val id = db.profiles().insert(Profile(name = "Old", tlsVerify = false))
        assertEquals(false, repository.byId(id)?.tlsVerify)
    }
}
