package com.github.jaui.wgtun.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Room needs a real SQLite, so the profile store is exercised on the device. */
@RunWith(AndroidJUnit4::class)
class ProfileDaoTest {

    private lateinit var db: WgTunDatabase
    private lateinit var dao: ProfileDao

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, WgTunDatabase::class.java).build()
        dao = db.profiles()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun aProfileSurvivesARoundTrip() = runBlocking {
        val id = dao.insert(
            Profile(
                name = "Home",
                serverUrl = "wss://example.org:443",
                pathPrefix = "secret",
                proto = Profile.Proto.TCP,
                tlsVerify = false,
                wgConfigOriginal = "[Interface]\n",
                tunnelEnabled = false,
            )
        )

        val loaded = dao.byId(id)!!
        assertEquals("Home", loaded.name)
        assertEquals("wss://example.org:443", loaded.serverUrl)
        assertEquals("secret", loaded.pathPrefix)
        // The enum goes through a converter, which is the part most likely to rot silently.
        assertEquals(Profile.Proto.TCP, loaded.proto)
        assertEquals(false, loaded.tlsVerify)
        assertEquals("[Interface]\n", loaded.wgConfigOriginal)
        assertEquals(false, loaded.tunnelEnabled)
    }

    @Test
    fun profilesAreListedByNameCaseInsensitively() = runBlocking {
        dao.insert(Profile(name = "zebra"))
        dao.insert(Profile(name = "Alpha"))
        dao.insert(Profile(name = "beta"))

        val names = dao.observeAll().first().map { it.name }

        assertEquals(listOf("Alpha", "beta", "zebra"), names)
    }

    @Test
    fun updatingKeepsTheSameRow() = runBlocking {
        val id = dao.insert(Profile(name = "Home"))

        dao.update(Profile(id = id, name = "Renamed"))

        assertEquals(1, dao.count())
        assertEquals("Renamed", dao.byId(id)?.name)
    }

    @Test
    fun deletingRemovesOnlyThatProfile() = runBlocking {
        val keep = dao.insert(Profile(name = "Keep"))
        val drop = dao.insert(Profile(name = "Drop"))

        dao.delete(Profile(id = drop, name = "Drop"))

        assertEquals(1, dao.count())
        assertNotNull(dao.byId(keep))
        assertNull(dao.byId(drop))
    }

    @Test
    fun observingASingleProfileEmitsNullOnceItIsGone() = runBlocking {
        val id = dao.insert(Profile(name = "Home"))
        assertNotNull(dao.observe(id).first())

        dao.delete(Profile(id = id, name = "Home"))

        assertNull(dao.observe(id).first())
    }

    @Test
    fun anEmptyStoreReportsItself() = runBlocking {
        assertEquals(0, dao.count())
        assertNull(dao.first())
        assertTrue(dao.observeAll().first().isEmpty())
    }
}
