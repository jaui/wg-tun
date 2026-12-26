package com.github.jaui.wgtun.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.data.WgTunDatabase
import com.github.jaui.wgtun.service.TunnelService
import com.github.jaui.wgtun.tunnel.TunnelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

/** What happens when Android does not let this app open a VPN. */
@RunWith(AndroidJUnit4::class)
class VpnConsentUiTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: WgTunDatabase
    private lateinit var repository: ProfileRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, WgTunDatabase::class.java).build()
        val store = PreferenceDataStoreFactory.create(scope = scope) {
            File(tmp.newFolder(), "test.preferences_pb")
        }
        repository = ProfileRepository(db.profiles(), store)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    /** Answers every dialog as if the user, or Android itself, had said no. */
    private object Declining : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                dispatchResult(requestCode, ActivityResult(Activity.RESULT_CANCELED, null))
            }
        }
    }

    @Test
    fun `a declined permission says why the switch jumped back`() {
        val id = runBlocking {
            repository.save(
                Profile(
                    name = "home",
                    serverUrl = "wss://vpn.example.net:443",
                    wgConfigOriginal = """
                        [Interface]
                        PrivateKey = iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM=
                        Address = 10.44.0.2/32
                        [Peer]
                        PublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=
                        AllowedIPs = 0.0.0.0/0
                    """.trimIndent(),
                )
            )
        }
        val viewModel = MainViewModel(repository, SavedStateHandle(), scope)
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides Declining) {
                WgTunApp(viewModel = viewModel, prepareVpn = { Intent("consent") })
            }
        }
        compose.waitUntil(10_000) { viewModel.profiles.value.isNotEmpty() }

        compose.onNodeWithTag(tagTunnelSwitch(id)).performClick()
        compose.waitUntil(10_000) { viewModel.message.value != null }

        compose.onNodeWithText("Tunnel not started").assertIsDisplayed()
        compose.onNodeWithText("VPN permission was not granted", substring = true).assertIsDisplayed()
        assertFalse(TunnelService.state.value == TunnelState.STARTING)
    }
}
