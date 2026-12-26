package com.github.jaui.wgtun.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.ConfigExporter
import com.github.jaui.wgtun.data.ImportResult
import com.github.jaui.wgtun.data.ImportedTunnel
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.ui.screen.LogScreen
import com.github.jaui.wgtun.ui.screen.SettingsScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The screens and dialogs that are not a tunnel: the log, the settings, the import report, QR. */
@RunWith(AndroidJUnit4::class)
class OverlaysAndScreensUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun tunnel(name: String, problem: String? = null, source: String = name) =
        ImportedTunnel(
            name = name,
            sourceName = source,
            originalText = "[Interface]\n",
            endpointHost = "vpn.example.net",
            problem = problem,
        )

    // -- log ----------------------------------------------------------------------------

    @Test
    fun `an empty log says so rather than showing nothing`() {
        compose.setContent { LogScreen(lines = emptyList(), onBack = {}, onShare = {}) }

        compose.onNodeWithText("No output yet.").assertIsDisplayed()
    }

    @Test
    fun `log lines are rendered, ANSI escapes and all`() {
        // The escape must become styling, not text -- rendering it literally is what this whole
        // path exists to avoid.
        val lines = listOf(
            "12:00:00   wstunnel says hello",
            "12:00:01 * the app says hello",
            "12:00:02   [32mgreen[0m text",
        )
        compose.setContent { LogScreen(lines = lines, onBack = {}, onShare = {}) }

        compose.onNodeWithText("wstunnel says hello", substring = true).assertIsDisplayed()
        compose.onNodeWithText("the app says hello", substring = true).assertIsDisplayed()
        compose.onNodeWithText("green text", substring = true).assertIsDisplayed()
        compose.onNodeWithText("[32m", substring = true).assertDoesNotExist()
    }

    @Test
    fun `clearing the log empties the buffer`() {
        LogBuffer.append("something happened")
        compose.setContent { LogScreen(lines = listOf("x"), onBack = {}, onShare = {}) }

        compose.onNodeWithContentDescription("Clear log").performClick()

        assertEquals("", LogBuffer.asText())
    }

    @Test
    fun `back and save report through`() {
        var back = false
        var shared: String? = null
        compose.setContent {
            LogScreen(lines = emptyList(), onBack = { back = true }, onShare = { shared = it })
        }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Save log").performClick()

        assertTrue(back)
        assertTrue(shared != null)
    }

    // -- settings -----------------------------------------------------------------------

    @Test
    fun `export all is offered with a count and disabled when there is nothing`() {
        var exported = false
        compose.setContent {
            SettingsScreen(
                profileCount = 0,
                onBack = {},
                onExportAll = { exported = true },
                onOpenLog = {},
                blockOnFailure = false,
                onBlockOnFailureChange = {},
            )
        }

        compose.onNodeWithText("Nothing to export yet").assertIsDisplayed()
        compose.onNodeWithTag(TAG_EXPORT_ALL).performClick()
        assertEquals(false, exported)
    }

    @Test
    fun `export all fires once there are profiles`() {
        var exported = false
        compose.setContent {
            SettingsScreen(
                profileCount = 3,
                onBack = {},
                onExportAll = { exported = true },
                onOpenLog = {},
                blockOnFailure = false,
                onBlockOnFailureChange = {},
            )
        }

        compose.onNodeWithText("3 profile(s), including their wstunnel settings").assertIsDisplayed()
        compose.onNodeWithTag(TAG_EXPORT_ALL).performClick()
        assertTrue(exported)
    }

    @Test
    fun `the battery hint is present, because losing the tunnel to it is silent`() {
        compose.setContent {
            SettingsScreen(
                profileCount = 1,
                onBack = {},
                onExportAll = {},
                onOpenLog = {},
                blockOnFailure = false,
                onBlockOnFailureChange = {},
            )
        }

        compose.onNodeWithText("Battery optimisation").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `blocking on failure is a switch that says what it does to the connection`() {
        var block by mutableStateOf(false)
        compose.setContent {
            SettingsScreen(
                profileCount = 1,
                onBack = {},
                onExportAll = {},
                onOpenLog = {},
                blockOnFailure = block,
                onBlockOnFailureChange = { block = it },
            )
        }

        compose.onNodeWithText("offline until you switch the tunnel off", substring = true)
            .assertExists()
        compose.onNodeWithTag(TAG_BLOCK_ON_FAILURE).performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag(TAG_BLOCK_ON_FAILURE).assertIsOn()
    }

    // -- add sheet ----------------------------------------------------------------------

    @Test
    fun `the add sheet offers the three ways in`() {
        var chosen: String? = null
        compose.setContent {
            AddTunnelSheet(
                onDismiss = {},
                onFromFile = { chosen = "file" },
                onFromQrCode = { chosen = "qr" },
                onCreateEmpty = { chosen = "empty" },
            )
        }

        compose.onNodeWithTag(TAG_SHEET_FROM_FILE).assertIsDisplayed()
        compose.onNodeWithTag(TAG_SHEET_FROM_QR).assertIsDisplayed()
        compose.onNodeWithTag(TAG_SHEET_EMPTY).performClick()

        assertEquals("empty", chosen)
    }

    // -- import report ------------------------------------------------------------------

    @Test
    fun `a clean import reports how many went in`() {
        compose.setContent {
            ImportDialog(ImportResult(listOf(tunnel("home"), tunnel("work")), emptyList())) {}
        }

        compose.onNodeWithText("Imported 2 tunnel(s)").assertIsDisplayed()
    }

    @Test
    fun `an unusable entry stays visible with its reason`() {
        // Silently dropping it is worse: the user is left wondering where their tunnel went.
        compose.setContent {
            ImportDialog(
                ImportResult(
                    listOf(tunnel("home"), tunnel("broken", problem = "has no [Peer] section")),
                    listOf("notes.txt (not a .conf)"),
                )
            ) {}
        }

        compose.onNodeWithText("broken").assertIsDisplayed()
        compose.onNodeWithText("has no [Peer] section").assertIsDisplayed()
        compose.onNodeWithText("notes.txt (not a .conf)").assertIsDisplayed()
    }

    @Test
    fun `a renamed tunnel says what it was called`() {
        compose.setContent {
            ImportDialog(ImportResult(listOf(tunnel("Büro")), emptyList())) {}
        }

        compose.onNodeWithText(
            "called 'Bro' in Android's VPN settings",
        ).assertIsDisplayed()
    }

    @Test
    fun `an empty import says nothing was found`() {
        compose.setContent { ImportDialog(ImportResult(emptyList(), emptyList())) {} }

        compose.onNodeWithText("Nothing imported").assertIsDisplayed()
        compose.onNodeWithText("No WireGuard configuration was found in that file.")
            .assertIsDisplayed()
    }

    // -- QR dialog ----------------------------------------------------------------------

    @Test
    fun `a profile is drawn as a QR code`() {
        val payload = ConfigExporter.toConfText(
            Profile(name = "home", serverUrl = "wss://vpn.example.net:443")
        )
        compose.setContent { QrCodeDialog(title = "home", payload = payload, onDismiss = {}) }

        compose.onNodeWithText("home").assertIsDisplayed()
        compose.onNodeWithTag(TAG_QR_IMAGE).assertExists()
    }

    @Test
    fun `an oversized payload explains itself instead of drawing nothing`() {
        compose.setContent {
            QrCodeDialog(title = "huge", payload = "x".repeat(5000), onDismiss = {})
        }

        compose.onNodeWithText("too large", substring = true).assertIsDisplayed()
        compose.onNodeWithTag(TAG_QR_IMAGE).assertDoesNotExist()
    }

    @Test
    fun `dismissing the QR dialog reports through`() {
        var dismissed = false
        compose.setContent {
            QrCodeDialog(title = "home", payload = "wg-tun", onDismiss = { dismissed = true })
        }

        compose.onNodeWithText("Done").performClick()

        assertTrue(dismissed)
    }

    @Test
    fun `the log goes on following once the buffer is full, but not while reading`() {
        // The new ones wrap, so they need more room than the ones they push out.
        fun line(number: Int) =
            "12:00:00   line $number." + if (number >= 1_000) " and more".repeat(40) else ""
        fun buffer(first: Int) = List(1_000) { line(first + it) }
        var first by mutableStateOf(0)
        compose.setContent {
            LogScreen(lines = buffer(first), onBack = {}, onShare = {}, firstNumber = first.toLong())
        }
        compose.onNodeWithText("line 999.", substring = true).assertIsDisplayed()

        // As many lines as before, but other ones.
        first = 5
        compose.onNodeWithText("line 1004.", substring = true).assertIsDisplayed()

        compose.onNodeWithTag(TAG_LOG_LINES).performTouchInput { swipeDown(startY = centerY) }
        compose.onNodeWithTag(TAG_LOG_LINES).performTouchInput { swipeDown(startY = centerY) }
        compose.waitForIdle()
        fun visible() = compose.onAllNodesWithText("line ", substring = true).fetchSemanticsNodes()
            .map { it.config[SemanticsProperties.Text].first().text }
        val read = visible()
        first = 10
        compose.waitForIdle()
        assertEquals("what is being read moves away", read, visible())
        compose.onNodeWithText("line 1009.", substring = true).assertDoesNotExist()

        repeat(10) { compose.onNodeWithTag(TAG_LOG_LINES).performTouchInput { swipeUp(startY = centerY) } }
        compose.onNodeWithText("line 1009.", substring = true).assertIsDisplayed()
        first = 15
        compose.onNodeWithText("line 1014.", substring = true).assertIsDisplayed()
    }
}
