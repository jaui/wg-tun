package com.github.jaui.wgtun.ui

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.ConfigExporter
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.data.WgTunDatabase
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

        fun conf(dns: String = "192.168.1.204") = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.10.10.2/32
            DNS = $dns

            [Peer]
            PublicKey = $PUBLIC_KEY
            AllowedIPs = 10.10.10.0/24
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
        // A single import is almost always meant to be used right away.
        assertEquals(Screen.Detail(saved.id), await(vm.screen) { it is Screen.Detail })
        // No dialog: everything went in and there is nothing to explain.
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
        assertFalse(saved.wgConfigOriginal, saved.wgConfigOriginal.contains("192.168.1.204"))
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
        // A rotation mid-edit used to throw the typing away.
        val id = repository.save(Profile(name = "home", serverUrl = "wss://a.b:443"))
        val vm = model()
        await(vm.profiles) { it.size == 1 }
        vm.openEditor(id)
        await(vm.screen) { it is Screen.Editor }
        vm.updateEditorForm(vm.editorForm.value!!.copy(name = "half typed"))

        assertEquals("half typed", model().editorForm.value?.name)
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
}
