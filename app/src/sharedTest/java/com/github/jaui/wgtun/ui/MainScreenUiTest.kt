package com.github.jaui.wgtun.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.tunnel.TunnelState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose UI tests for the main screen's cards.
 *
 * Lives in src/sharedTest, so the same tests run twice: on the JVM under Robolectric
 * (`:app:testDebugUnitTest`) and on a device or emulator (`:app:connectedDebugAndroidTest`).
 *
 * Fields are addressed by test tag rather than by text, because several legitimately hold the
 * same value — both ports default to 51820, so a text match is inherently ambiguous.
 */
@RunWith(AndroidJUnit4::class)
class MainScreenUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val form = FormState(
        serverUrl = "wss://example.org:443",
        pathPrefix = "s3cret",
        localPort = "51820",
        remoteHost = "127.0.0.1",
        remotePort = "51821",
        udpTimeoutSec = "0",
        rustLog = "info",
    )

    @Test
    fun transportOnlyStateIsLabelledAsSuch() {
        compose.setContent {
            WgTunTheme { StatusCard(state = TunnelState.WS_UP, error = null, profileName = null) }
        }
        compose.onNodeWithText("Transport up").assertIsDisplayed()
        // The distinction matters: at WS_UP the official WireGuard app still has to be told
        // to connect, at WG_UP nothing further is needed.
        compose.onNodeWithText("Transport only", substring = true).assertIsDisplayed()
    }

    @Test
    fun fullyConnectedStateIsLabelledAsSuch() {
        compose.setContent {
            WgTunTheme { StatusCard(state = TunnelState.WG_UP, error = null, profileName = "Home") }
        }
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Home").assertIsDisplayed()
    }

    @Test
    fun degradedStateExplainsThatWireGuardStaysUp() {
        compose.setContent {
            WgTunTheme {
                StatusCard(state = TunnelState.DEGRADED, error = null, profileName = null)
            }
        }
        compose.onNodeWithText("Reconnecting").assertIsDisplayed()
        // Leaving WireGuard up across a transport hiccup is deliberate, so it must be said.
        compose.onNodeWithText("left", substring = true).assertIsDisplayed()
    }

    @Test
    fun statusCardSurfacesTheFailureReason() {
        compose.setContent {
            WgTunTheme {
                StatusCard(state = TunnelState.FAILED, error = "wstunnel exited with code 1.", profileName = null)
            }
        }
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.onNodeWithText("wstunnel exited with code 1.").assertIsDisplayed()
    }

    @Test
    fun settingsFieldsAreLockedWhileTheTunnelIsUp() {
        compose.setContent {
            WgTunTheme { ServerCard(form = form, enabled = false, onChange = {}) }
        }
        compose.onNodeWithTag(TAG_SERVER_URL).assertIsNotEnabled()
        compose.onNodeWithTag(TAG_PATH_PREFIX).assertIsNotEnabled()
    }

    @Test
    fun settingsFieldsAreEditableWhenIdle() {
        compose.setContent {
            WgTunTheme { ServerCard(form = form, enabled = true, onChange = {}) }
        }
        compose.onNodeWithTag(TAG_SERVER_URL).assertIsEnabled()
    }

    @Test
    fun editingTheServerUrlReportsTheNewValue() {
        var latest: FormState? = null
        compose.setContent {
            // Hoist the state exactly as MainScreen does, otherwise the field never reflects
            // what was typed and the test would assert against a frozen value.
            var state by remember { mutableStateOf(form) }
            WgTunTheme {
                ServerCard(
                    form = state,
                    enabled = true,
                    onChange = { state = it; latest = it },
                )
            }
        }

        compose.onNodeWithTag(TAG_SERVER_URL).performTextClearance()
        compose.onNodeWithTag(TAG_SERVER_URL).performTextInput("wss://other.example:443")

        assertEquals("wss://other.example:443", latest?.serverUrl)
    }

    @Test
    fun portFieldsRejectNonDigits() {
        var latest: FormState? = null
        compose.setContent {
            var state by remember { mutableStateOf(form) }
            WgTunTheme {
                ServerCard(
                    form = state,
                    enabled = true,
                    onChange = { state = it; latest = it },
                )
            }
        }

        compose.onNodeWithTag(TAG_LOCAL_PORT).performTextClearance()
        compose.onNodeWithTag(TAG_LOCAL_PORT).performTextInput("5a1b8c")

        // The value is parsed with toIntOrNull; a stray letter would silently become port 0.
        assertEquals("518", latest?.localPort)
    }

    @Test
    fun emptyLogShowsAPlaceholder() {
        compose.setContent { WgTunTheme { LogCard(lines = emptyList()) } }
        compose.onNodeWithText("No output yet.").assertIsDisplayed()
    }

    @Test
    fun logLinesAreRendered() {
        compose.setContent {
            WgTunTheme {
                LogCard(lines = listOf("12:00:00 * exec libwstunnel.so client", "12:00:01   listening"))
            }
        }
        compose.onNodeWithText("12:00:00 * exec libwstunnel.so client").assertIsDisplayed()
    }

    @Test
    fun ansiEscapesAreRenderedAsStyleRatherThanText() {
        val esc = Char(27)
        compose.setContent {
            WgTunTheme {
                LogCard(lines = listOf("12:00:02   $esc[33m WARN$esc[0m dns fallback"))
            }
        }

        // The semantics tree carries the AnnotatedString's text, so a passing match here means the
        // escapes became styling instead of the garbage the log used to show.
        compose.onNodeWithText("12:00:02    WARN dns fallback").assertIsDisplayed()
    }
}
