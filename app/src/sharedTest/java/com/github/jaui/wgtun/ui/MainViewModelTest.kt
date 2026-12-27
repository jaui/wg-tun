package com.github.jaui.wgtun.ui

import android.database.sqlite.SQLiteFullException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.ConfigExporter
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.ProfileDao
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.data.WgTunDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The navigation stack, the selection, and the import path.
 *
 * All three used to live in `remember`s inside the single screen and died on rotation; the point
 * of moving them here is that they now go through a [SavedStateHandle], and this is where that is
 * actually checked. Runs under Robolectric on the JVM and unchanged on a device.
 */
@RunWith(AndroidJUnit4::class)
class MainViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: WgTunDatabase
    private lateinit var store: DataStore<Preferences>
    private lateinit var repository: ProfileRepository
    private lateinit var savedState: SavedStateHandle
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private companion object {
        /** Generous: this only ever elapses when something is actually broken. */
        const val AWAIT_TIMEOUT_MS = 10_000L

        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        const val PUBLIC_KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="

        fun conf(dns: String = "192.168.77.53") = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.44.0.2/32
            DNS = $dns

            [Peer]
            PublicKey = $PUBLIC_KEY
            AllowedIPs = 10.44.0.0/24
            Endpoint = vpn.example.net:51820
        """.trimIndent()
    }

    /**
     * `viewModelScope` is hard-wired to `Dispatchers.Main`, which Robolectric backs with the real
     * main looper — so `advanceUntilIdle()` would drive the test scheduler while the work under
     * test sat somewhere else entirely, and assertions would race the coroutines they are meant
     * to be waiting for.
     *
     * Unconfined rather than standard: the navigation and selection flows are `stateIn(…,
     * SharingStarted.Eagerly)`, and under a queueing dispatcher their collectors would not have
     * started yet when a test reads `.value` right after constructing the ViewModel. `runTest`
     * adopts this dispatcher's scheduler, so `advanceUntilIdle()` still drives the database work.
     */
    @Before
    fun setUp() {
        // One @Before, because JUnit does not order them: installing the Main dispatcher has to
        // happen before anything can launch on it.
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        modelScope = CoroutineScope(SupervisorJob() + dispatcher)

        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, WgTunDatabase::class.java).build()
        store = PreferenceDataStoreFactory.create(scope = storeScope) {
            File(tmp.newFolder(), "test.preferences_pb")
        }
        repository = ProfileRepository(db.profiles(), store)
        savedState = SavedStateHandle()
    }

    /**
     * Order matters, which is why this is one method and not three.
     *
     * `viewModelScope` runs on `Dispatchers.Main`, and the ViewModel is never cleared here — so
     * a coroutine still waiting on Room can resume after the test body has finished. Resetting
     * the Main dispatcher while that is in flight throws "Dispatchers.Main is used concurrently
     * with setting it", and it surfaces in whichever test happens to run next.
     */
    @After
    fun tearDown() {
        modelScope.cancel()
        storeScope.cancel()
        db.close()
        Dispatchers.resetMain()
    }

    /**
     * The scope every ViewModel under test runs on, cancelled in [tearDown].
     *
     * Built in [setUp] rather than as a field: field initialisers run before `@Before`, so a
     * scope wired to `Dispatchers.Main` there would capture whatever was installed *before*
     * `setMain`. Sharing the one test dispatcher keeps the ViewModel's coroutines on the same
     * scheduler `runTest` drives.
     */
    private lateinit var modelScope: CoroutineScope

    private fun model() = MainViewModel(repository, savedState, modelScope)

    /**
     * Waits for a fire-and-forget write to become observable.
     *
     * `advanceUntilIdle()` is not enough for these: Room dispatches to its own executor and
     * DataStore to its own scope, both on real threads that the test scheduler knows nothing
     * about. Stepping out to `Dispatchers.Default` puts `withTimeout` back on real time, so the
     * wait is a wait rather than an instant virtual-time expiry.
     */
    private suspend fun <T> await(source: Flow<T>, predicate: (T) -> Boolean): T =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { source.first(predicate) }
        }

    private suspend fun awaitProfiles(count: Int): List<Profile> =
        await(repository.profiles) { it.size == count }

    // -- navigation ---------------------------------------------------------------------

    @Test
    fun `the list is where the app starts`() = runTest {
        assertEquals(Screen.List, model().screen.value)
    }

    @Test
    fun `navigating and going back walk the stack`() = runTest {
        val vm = model()

        vm.navigateTo(Screen.Detail(3))
        assertEquals(Screen.Detail(3), vm.screen.value)

        vm.navigateTo(Screen.Editor(3))
        assertEquals(Screen.Editor(3), vm.screen.value)

        assertTrue(vm.goBack())
        assertEquals(Screen.Detail(3), vm.screen.value)
        assertTrue(vm.goBack())
        assertEquals(Screen.List, vm.screen.value)
    }

    @Test
    fun `back at the root reports that the system should handle it`() = runTest {
        // Otherwise the app would swallow the gesture and become impossible to leave.
        assertFalse(model().goBack())
    }

    @Test
    fun `the same destination twice does not stack`() = runTest {
        val vm = model()

        vm.navigateTo(Screen.Detail(3))
        vm.navigateTo(Screen.Detail(3))

        assertTrue(vm.goBack())
        assertEquals(Screen.List, vm.screen.value)
    }

    @Test
    fun `replaceWith swaps the top entry rather than growing the stack`() = runTest {
        // Saving in the editor should land on the detail view, not behind it.
        val vm = model()

        vm.navigateTo(Screen.Editor(3))
        vm.replaceWith(Screen.Detail(3))

        assertEquals(Screen.Detail(3), vm.screen.value)
        assertTrue(vm.goBack())
        assertEquals(Screen.List, vm.screen.value)
    }

    @Test
    fun `the stack survives a new ViewModel over the same saved state`() = runTest {
        // Which is what a rotation is.
        model().navigateTo(Screen.Detail(7))

        assertEquals(Screen.Detail(7), model().screen.value)
    }

    @Test
    fun `an unknown route falls back to the list instead of crashing`() {
        // A stack saved by an older version can name a destination this one no longer has.
        assertEquals(Screen.List, Screen.of("gallery:9"))
        assertEquals(Screen.Detail(0), Screen.of("detail:not-a-number"))
    }

    // -- selection ----------------------------------------------------------------------

    @Test
    fun `selection toggles and clears`() = runTest {
        val vm = model()

        vm.toggleSelection(1)
        vm.toggleSelection(2)
        assertEquals(setOf(1L, 2L), vm.selection.value)

        vm.toggleSelection(1)
        assertEquals(setOf(2L), vm.selection.value)

        vm.clearSelection()
        assertEquals(emptySet<Long>(), vm.selection.value)
    }

    @Test
    fun `back leaves the selection before it leaves the screen`() = runTest {
        val vm = model()
        vm.navigateTo(Screen.Detail(1))
        vm.toggleSelection(1)

        assertTrue(vm.goBack())
        assertEquals(emptySet<Long>(), vm.selection.value)
        assertEquals(Screen.Detail(1), vm.screen.value)
    }

    @Test
    fun `the selection survives a new ViewModel over the same saved state`() = runTest {
        model().toggleSelection(4)

        assertEquals(setOf(4L), model().selection.value)
    }

    @Test
    fun `select all takes every stored profile`() = runTest {
        val a = repository.save(Profile(name = "a"))
        val b = repository.save(Profile(name = "b"))
        val vm = model()
        await(vm.profiles) { it.size == 2 }

        vm.selectAll()

        assertEquals(setOf(a, b), vm.selection.value)
    }

    // -- import -------------------------------------------------------------------------

    @Test
    fun `importing a single conf saves it and opens it`() = runTest {
        val vm = model()

        vm.importText(conf(), "home.conf")

        val saved = awaitProfiles(1).single()
        assertEquals("home", saved.name)
        // Off, like it always was for an import: the file does not ask for verification.
        assertFalse(saved.tlsVerify)
        // A single import is almost always meant to be used right away.
        assertEquals(Screen.Detail(saved.id), await(vm.screen) { it is Screen.Detail })
        // Which has to be said, although the file did not.
        val remark = await(vm.importResult) { it != null }!!.usable.single().remarks().single()
        assertTrue(remark, "certificate" in remark)
    }

    @Test
    fun `an import with nothing to explain raises no dialog`() = runTest {
        val vm = model()

        vm.importText("# [WSTunnel]\n# Name = own\n# TlsVerify = true\n\n" + conf())

        await(vm.screen) { it is Screen.Detail }
        assertNull(vm.importResult.value)
    }

    @Test
    fun `importing a zip saves one profile per entry`() = runTest {
        val out = ByteArrayOutputStream()
        ConfigExporter.toZip(
            listOf(
                Profile(name = "home", serverUrl = "wss://a.b:443", wgConfigOriginal = conf()),
                Profile(name = "work", serverUrl = "wss://c.d:443", wgConfigOriginal = conf()),
            ),
            out,
        )
        val vm = model()

        vm.import(out.toByteArray().inputStream(), "export.zip")

        val saved = awaitProfiles(2)
        assertEquals(setOf("home", "work"), saved.map { it.name }.toSet())
        // The wstunnel block came back with them.
        assertEquals(
            setOf("wss://a.b:443", "wss://c.d:443"),
            saved.map { it.serverUrl }.toSet(),
        )
        // More than one tunnel: no automatic navigation, the list is where they landed.
        assertEquals(Screen.List, vm.screen.value)
    }

    @Test
    fun `a partly broken zip imports what it can and reports the rest`() = runTest {
        val out = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("good.conf"))
            zip.write(conf().toByteArray())
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry("bad.conf"))
            zip.write("[Interface]\nPrivateKey = nonsense\n".toByteArray())
            zip.closeEntry()
        }
        val vm = model()

        vm.import(out.toByteArray().inputStream(), "export.zip")

        assertEquals(listOf("good"), awaitProfiles(1).map { it.name })
        val reported = await(vm.importResult) { it != null }!!
        assertEquals(1, reported.usable.size)
        assertEquals(1, reported.tunnels.count { !it.isUsable })
    }

    @Test
    fun `a file with settings to look at is imported and explained`() = runTest {
        val vm = model()

        vm.importText("# [WSTunnel]\n# Name = gift\n# LocalBind = 0.0.0.0\n\n" + conf())

        awaitProfiles(1)
        assertEquals(1, await(vm.importResult) { it != null }!!.usable.size)
    }

    @Test
    fun `an unreadable file reports an error and saves nothing`() = runTest {
        val vm = model()

        vm.importText("this is not a config", "junk.conf")

        assertNotNull(await(vm.importResult) { it != null })
        assertTrue(repository.profiles.first().isEmpty())
    }

    // -- activation ---------------------------------------------------------------------

    @Test
    fun `activating marks the profile active and hands it back`() = runTest {
        val id = repository.save(
            Profile(name = "home", serverUrl = "wss://a.b:443", wgConfigOriginal = conf())
        )
        val vm = model()

        val profile = vm.activate(id)

        assertNotNull(profile)
        assertEquals(id, repository.currentActive()!!.id)
    }

    @Test
    fun `an unstartable profile is refused with a reason instead of activated`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = ""))
        val vm = model()

        assertNull(vm.activate(id))
        assertEquals("Server URL is empty.", vm.lastValidationError.value)
    }

    // -- editing ------------------------------------------------------------------------

    @Test
    fun `a rename is persisted by the first save, not the second`() = runTest {
        // Reported from a device: editing the tunnel name only took effect on the second attempt.
        val id = repository.save(
            Profile(name = "home", serverUrl = "wss://a.b:443", wgConfigOriginal = conf())
        )
        val vm = model()
        await(vm.profiles) { it.size == 1 }

        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }
        vm.updateEditorForm(vm.editorForm.value!!.copy(name = "renamed"))
        vm.saveEditor()

        val saved = await(repository.profiles) { it.single().name == "renamed" }.single()
        assertEquals("renamed", saved.name)
        // The interface name follows the profile name; there is nothing else to keep in step.
        assertEquals("renamed", saved.tunnelName)
        assertEquals(Screen.Detail(id), await(vm.screen) { it is Screen.Detail })
    }

    @Test
    fun `editing the DNS server is persisted by the first save`() = runTest {
        // Named in the report, and the field that made the difference: it is a structured
        // WireGuard field, so it only reaches the database via WgConfigForm.toConfigText().
        val id = repository.save(
            Profile(name = "home", serverUrl = "wss://a.b:443", wgConfigOriginal = conf())
        )
        val vm = model()
        await(vm.profiles) { it.size == 1 }

        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }
        val form = vm.editorForm.value!!
        vm.updateEditorForm(form.withWgForm(form.wgForm!!.copy(dnsServers = "1.1.1.1")))
        vm.saveEditor()

        val saved = await(repository.profiles) {
            it.single().wgConfigOriginal.contains("1.1.1.1")
        }.single()
        assertTrue(saved.wgConfigOriginal, saved.wgConfigOriginal.contains("DNS = 1.1.1.1"))
        assertFalse(saved.wgConfigOriginal, saved.wgConfigOriginal.contains("192.168.77.53"))
    }

    @Test
    fun `the detail view sees the rename straight away`() = runTest {
        // The other half of the same report: saved but not shown.
        val id = repository.save(
            Profile(name = "home", serverUrl = "wss://a.b:443", wgConfigOriginal = conf())
        )
        val vm = model()
        await(vm.profiles) { it.size == 1 }

        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }
        vm.updateEditorForm(vm.editorForm.value!!.copy(name = "Zuhause"))
        vm.saveEditor()
        await(vm.screen) { it is Screen.Detail }

        // Through the flow the UI collects, which is the only way the detail view can learn of it.
        assertEquals("Zuhause", await(vm.profiles) { it.single().name == "Zuhause" }.single().name)
        assertEquals("Zuhause", vm.profiles.value.first { it.id == id }.name)
    }

    @Test
    fun `an edit made elsewhere reaches the profile list without another navigation`() {
        // The detail view renders from this flow. It used to read `profiles.value` through a
        // helper, which is not a Compose state read -- so a save that landed after the screen
        // was composed never arrived, and only the next navigation brought it in.
        runTest {
            val id = repository.save(
                Profile(name = "home", serverUrl = "wss://a.b:443", wgConfigOriginal = conf())
            )
            val vm = model()
            await(vm.profiles) { it.size == 1 }

            repository.save(repository.byId(id)!!.copy(wgConfigOriginal = conf(dns = "1.1.1.1")))

            assertTrue(
                await(vm.profiles) { it.single().wgConfigOriginal.contains("1.1.1.1") }
                    .single().wgConfigOriginal.contains("1.1.1.1")
            )
        }
    }

    @Test
    fun `every editable field survives a single save`() = runTest {
        val id = repository.save(
            Profile(name = "home", serverUrl = "wss://a.b:443", wgConfigOriginal = conf())
        )
        val vm = model()
        await(vm.profiles) { it.size == 1 }

        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }
        vm.updateEditorForm(
            vm.editorForm.value!!.copy(
                name = "Zuhause",
                serverUrl = "wss://new.example:8443",
                pathPrefix = "s3cr3t",
                localBind = "0.0.0.0",
                localPort = "51999",
                remoteHost = "10.0.0.1",
                remotePort = "51998",
                proto = Profile.Proto.TCP,
                udpTimeoutSec = "90",
                tlsVerify = true,
                sniOverride = "cdn.example",
                httpProxy = "http://proxy:3128",
                connectionRetryMaxBackoffSec = "45",
                websocketPingFrequencySec = "15",
                rustLog = "debug",
                mtu = "1420",
            )
        )
        vm.saveEditor()
        await(vm.screen) { it is Screen.Detail }

        val saved = await(repository.profiles) { it.single().name == "Zuhause" }.single()
        assertEquals("Zuhause", saved.tunnelName)
        assertEquals("wss://new.example:8443", saved.serverUrl)
        assertEquals("s3cr3t", saved.pathPrefix)
        assertEquals("0.0.0.0", saved.localBind)
        assertEquals(51999, saved.localPort)
        assertEquals("10.0.0.1", saved.remoteHost)
        assertEquals(51998, saved.remotePort)
        assertEquals(Profile.Proto.TCP, saved.proto)
        assertEquals(90, saved.udpTimeoutSec)
        assertEquals(true, saved.tlsVerify)
        assertEquals("cdn.example", saved.sniOverride)
        assertEquals("http://proxy:3128", saved.httpProxy)
        assertEquals(45, saved.connectionRetryMaxBackoffSec)
        assertEquals(15, saved.websocketPingFrequencySec)
        assertEquals("debug", saved.rustLog)
        assertEquals(1420, saved.mtu)
        // The id must not change -- a save that inserted instead of updating would leave two.
        assertEquals(id, saved.id)
    }

    @Test
    fun `a new profile is inserted once, not on every save`() = runTest {
        val vm = model()

        vm.openEditor(Screen.NEW_PROFILE_ID)
        await(vm.screen) { it is Screen.Editor }
        vm.updateEditorForm(
            vm.editorForm.value!!.copy(name = "fresh", serverUrl = "wss://a.b:443")
        )
        vm.saveEditor()

        assertEquals(listOf("fresh"), awaitProfiles(1).map { it.name })
    }

    @Test
    fun `the editor form is dropped on cancel but not the stored profile`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443"))
        val vm = model()
        await(vm.profiles) { it.size == 1 }

        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }
        vm.updateEditorForm(vm.editorForm.value!!.copy(name = "discarded"))
        vm.cancelEditor()

        assertNull(vm.editorForm.value)
        assertEquals("home", repository.byId(id)!!.name)
    }

    @Test
    fun `the editor form survives a new ViewModel over the same saved state`() = runTest {
        // Which is what the end of the process is; a rotation keeps the ViewModel itself.
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443"))
        val vm = model()
        await(vm.profiles) { it.size == 1 }
        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }
        vm.updateEditorForm(vm.editorForm.value!!.copy(name = "half typed"))

        val restored = model()
        assertEquals("half typed", await(restored.editorForm) { it != null }?.name)
        // Nothing secret was touched, so there is nothing to say.
        assertNull(restored.message.value)
    }

    @Test
    fun `deleting removes the profiles and leaves no selection behind`() = runTest {
        val a = repository.save(Profile(name = "a"))
        repository.save(Profile(name = "b"))
        val vm = model()
        vm.toggleSelection(a)

        vm.delete(setOf(a))

        assertEquals(listOf("b"), awaitProfiles(1).map { it.name })
        assertEquals(emptySet<Long>(), await(vm.selection) { it.isEmpty() })
    }

    @Test
    fun `secrets are not in the saved state, and their loss is announced`() = runTest {
        val id = repository.save(
            Profile(name = "home", serverUrl = "wss://a.b:443", pathPrefix = "stored-prefix",
                wgConfigOriginal = conf())
        )
        val vm = model()
        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }
        val form = vm.editorForm.value!!
        vm.updateEditorForm(
            form.withWgForm(form.wgForm!!.copy(dnsServers = "1.1.1.1"))
                .copy(pathPrefix = "typed-prefix", httpProxy = "me:typed-password@proxy:1")
        )

        val everything = savedState.keys().joinToString { "$it=${flatten(savedState.get<Any>(it))}" }
        assertTrue(everything, "1.1.1.1" in everything)
        listOf("typed-prefix", "stored-prefix", "typed-password", PRIVATE_KEY).forEach {
            assertFalse("$it leaked: $everything", it in everything)
        }

        val restored = model()
        val after = await(restored.editorForm) { it != null }!!
        assertEquals("1.1.1.1", after.wgForm!!.dnsServers)
        assertEquals("the stored key has to come back", PRIVATE_KEY, after.wgForm!!.privateKey)
        assertEquals("stored-prefix", after.pathPrefix)
        val notice = await(restored.message) { it != null }!!.text
        assertTrue(notice, "path prefix, HTTP proxy." in notice)
    }

    @Test
    fun `a password in the server URL is not saved before its at sign is typed either`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443"))
        val vm = model()
        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }

        vm.updateEditorForm(vm.editorForm.value!!.copy(serverUrl = "wss://me:typed-pw"))
        val everything = savedState.keys().joinToString { "$it=${flatten(savedState.get<Any>(it))}" }
        assertFalse(everything, "typed-pw" in everything)

        val restored = model()
        assertEquals("wss://a.b:443", await(restored.editorForm) { it != null }!!.serverUrl)
        val notice = await(restored.message) { it != null }!!.text
        assertTrue(notice, "server URL." in notice)
    }

    private fun flatten(value: Any?): String = when (value) {
        is android.os.Bundle ->
            @Suppress("DEPRECATION") value.keySet().joinToString { "$it=${flatten(value.get(it))}" }
        is Array<*> -> value.joinToString { flatten(it) }
        is LongArray -> value.joinToString()
        else -> "$value"
    }

    @Test
    fun `leaving the editor with the back gesture forgets the form`() = runTest {
        val vm = model()
        vm.openEditor(Screen.NEW_PROFILE_ID)
        await(vm.screen) { it is Screen.Editor }

        vm.goBack()

        assertNull(vm.editorForm.value)
        assertFalse("editor" in savedState.keys())
    }

    @Test
    fun `a new profile verifies certificates, an existing one keeps its setting`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443"))
        val vm = model()

        vm.openEditor(id)
        assertFalse(await(vm.editorForm) { it?.id == id }!!.tlsVerify)
        vm.cancelEditor()

        vm.openEditor(Screen.NEW_PROFILE_ID)
        assertTrue(await(vm.editorForm) { it?.id == 0L }!!.tlsVerify)
    }

    @Test
    fun `saving returns to the detail view the editor was opened from`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443"))
        val vm = model()
        vm.navigateTo(Screen.Detail(id))
        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }

        vm.saveEditor()
        assertEquals(Screen.Detail(id), await(vm.screen) { it is Screen.Detail })

        vm.goBack()
        assertEquals("a second copy of the detail view", Screen.List, vm.screen.value)
    }

    @Test
    fun `a restart is offered for the running profile, and only if it changed`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443", tunnelName = "home"))
        val vm = model()
        suspend fun save(running: Long?, change: (FormState) -> FormState): Long? {
            vm.openEditor(id)
            await(vm.screen) { it is Screen.Editor }
            vm.updateEditorForm(change(vm.editorForm.value!!))
            vm.saveEditor(running)
            await(vm.screen) { it is Screen.Detail }
            return vm.restartOffer.value
        }

        assertNull(save(id) { it })
        assertNull(save(null) { it.copy(serverUrl = "wss://c.d:443") })
        assertNull(save(id + 1) { it.copy(serverUrl = "wss://e.f:443") })
        assertEquals(id, save(id) { it.copy(serverUrl = "wss://g.h:443") })
    }

    // -- deleting -----------------------------------------------------------------------------

    @Test
    fun `the tunnel is stopped before its profile is deleted`() = runTest {
        val id = repository.save(Profile(name = "home"))
        val vm = model()
        var presentWhileStopping: Boolean? = null

        vm.delete(setOf(id)) {
            presentWhileStopping = repository.byId(id) != null
            true
        }

        awaitProfiles(0)
        assertEquals(true, presentWhileStopping)
    }

    @Test
    fun `a tunnel that cannot be stopped keeps its profile`() = runTest {
        val id = repository.save(Profile(name = "home"))
        val vm = model()

        vm.delete(setOf(id)) { false }

        assertEquals("Nothing deleted", await(vm.message) { it != null }!!.title)
        assertNotNull(repository.byId(id))
    }

    // -- exporting ----------------------------------------------------------------------------

    private suspend fun export(vm: MainViewModel, vararg ids: Long): MainViewModel.ExportRequest {
        vm.requestConfirmation(Guarded.Export(ids.toList()))
        vm.onConfirmed()
        return await(vm.exportRequest) { it != null }!!.also { vm.onExportDialogOpened() }
    }

    @Test
    fun `an export survives the process while the save dialog is open`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443"))
        assertEquals(
            MainViewModel.ExportRequest("home.conf", isArchive = false),
            export(model(), id),
        )

        val out = ByteArrayOutputStream()
        val closed = CompletableDeferred<Unit>()
        model().writeExport {
            object : java.io.FilterOutputStream(out) {
                override fun close() = super.close().also { closed.complete(Unit) }
            }
        }
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { closed.await() } }

        assertEquals(ConfigExporter.toConfText(repository.byId(id)!!), out.toString("UTF-8"))
    }

    @Test
    fun `an export that knows nothing to write says so`() = runTest {
        val vm = model()
        vm.writeExport { ByteArrayOutputStream() }
        assertEquals("Export failed", await(vm.message) { it != null }!!.title)
    }

    @Test
    fun `an export that cannot be written says so`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443"))
        val broken = object : java.io.OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("disk full")
        }

        for (open in listOf<() -> java.io.OutputStream?>({ null }, { broken }, { error("no access") })) {
            val vm = model()
            export(vm, id)
            vm.writeExport(open)
            assertEquals("Export failed", await(vm.message) { it != null }!!.title)
        }
    }

    @Test
    fun `a document that cannot be opened is reported`() = runTest {
        val vm = model()
        vm.importDocument { throw java.io.IOException("The file could not be opened.") }
        assertEquals("The file could not be opened.", await(vm.importError) { it != null })
    }

    // -- confirming ownership -----------------------------------------------------------------

    @Test
    fun `nothing happens without the confirmation, and it only counts once`() = runTest {
        val id = repository.save(Profile(name = "home"))
        val vm = model()

        vm.requestConfirmation(Guarded.ShowQrCode(id))
        assertNull(vm.qrProfileId.value)
        vm.onConfirmationFailed(null)
        vm.onConfirmed()
        assertNull("a cancelled request went through", vm.qrProfileId.value)

        vm.requestConfirmation(Guarded.ShowQrCode(id))
        vm.onConfirmed()
        assertEquals(id, vm.qrProfileId.value)
    }

    @Test
    fun `secrets are locked again when the screen or the app is left`() = runTest {
        val vm = model()
        fun unlock() {
            vm.requestConfirmation(Guarded.RevealSecrets)
            vm.onConfirmed()
            assertTrue(vm.secretsUnlocked.value)
        }
        vm.navigateTo(Screen.Detail(1))

        unlock()
        vm.navigateTo(Screen.Editor(1))
        assertFalse(vm.secretsUnlocked.value)

        unlock()
        vm.goBack()
        assertFalse(vm.secretsUnlocked.value)

        unlock()
        vm.lockSecrets()
        assertFalse(vm.secretsUnlocked.value)
    }

    @Test
    fun `the start waiting for the VPN dialog survives the process, and is used once`() = runTest {
        model().awaitVpnConsent(7)

        val vm = model()
        assertEquals(7L, vm.takePendingStart())
        assertNull(vm.takePendingStart())
    }

    // -- a database that cannot be written ----------------------------------------------------------

    /** What a full disk does to every write. Unhandled, it takes the process and the tunnel along. */
    private class FullDao(private val dao: ProfileDao) : ProfileDao by dao {
        override suspend fun insert(profile: Profile): Long = throw full()
        override suspend fun update(profile: Profile) = throw full()
        override suspend fun delete(profile: Profile) = throw full()

        private fun full() = SQLiteFullException("database or disk is full")
    }

    private fun modelWithFullDisk() =
        MainViewModel(ProfileRepository(FullDao(db.profiles()), store), savedState, modelScope)

    private suspend fun assertReported(vm: MainViewModel) {
        val message = await(vm.message) { it != null }!!
        assertTrue(message.text, "disk is full" in message.text)
    }

    @Test
    fun `an import that cannot be stored is reported`() = runTest {
        val vm = modelWithFullDisk()
        vm.importText(conf(), "home.conf")

        assertReported(vm)
        assertEquals(Screen.List, vm.screen.value)
    }

    @Test
    fun `an edit that cannot be stored is reported and stays in the editor`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.example"))
        val vm = modelWithFullDisk()
        vm.openEditor(id)
        await(vm.editorForm) { it != null }
        vm.updateEditorForm(vm.editorForm.value!!.copy(name = "typed"))

        vm.saveEditor()

        assertReported(vm)
        assertEquals("typed", vm.editorForm.value!!.name)
        assertEquals(Screen.Editor(id), vm.screen.value)
    }

    @Test
    fun `a profile that cannot be deleted is reported`() = runTest {
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.example"))
        val vm = modelWithFullDisk()
        vm.delete(setOf(id))

        assertReported(vm)
        assertNotNull(repository.byId(id))
    }

    @Test
    fun `saving twice in a row stores a new profile once`() = runTest {
        // The first write is held up, so that the second tap falls right into it.
        val gate = CompletableDeferred<Unit>()
        val slow = object : ProfileDao by db.profiles() {
            override suspend fun insert(profile: Profile): Long {
                gate.await()
                return db.profiles().insert(profile)
            }
        }
        val vm = MainViewModel(ProfileRepository(slow, store), savedState, modelScope)
        vm.openEditor(Screen.NEW_PROFILE_ID)
        await(vm.editorForm) { it != null }
        vm.updateEditorForm(vm.editorForm.value!!.copy(name = "new", serverUrl = "wss://a.example"))

        vm.saveEditor()
        vm.saveEditor()
        gate.complete(Unit)

        await(vm.screen) { it is Screen.Detail }
        assertEquals(1, awaitProfiles(1).size)
        // Long enough for a second insert, had there been one.
        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(300) }
        assertEquals(1, repository.profiles.first().size)
    }

    @Test
    fun `a profile nothing would go through is refused at the switch`() = runTest {
        val noRoute = conf().replace("AllowedIPs = 10.44.0.0/24\n", "")
        val id = repository.save(
            Profile(name = "old", serverUrl = "wss://a.example", wgConfigOriginal = noRoute)
        )
        val vm = model()

        assertNull(vm.activate(id))
        assertTrue(vm.lastValidationError.value!!.contains("allowed IPs"))
        assertNotNull("it is still the user's", repository.byId(id))
    }

    @Test
    fun `a server password with a slash in it is not in the saved state`() = runTest {
        val vm = model()
        vm.openEditor(Screen.NEW_PROFILE_ID)
        await(vm.editorForm) { it != null }
        vm.updateEditorForm(vm.editorForm.value!!.copy(serverUrl = "wss://me:pa/ss@host.example"))

        val bundle = savedState.get<android.os.Bundle>("editor")!!
        assertFalse(bundle.keySet().any { "pa/ss" in bundle.getString(it).orEmpty() })
    }
}
