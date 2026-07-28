package com.github.jaui.wgtun.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.ImportResult
import com.github.jaui.wgtun.data.ImportedTunnel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The import dialog, and what taking over an imported tunnel does to the form.
 *
 * Lives in src/sharedTest, so these run on the JVM under Robolectric and again on a device.
 *
 * The `applyImported` tests are the important ones: they pin the rule that the forwarding target
 * is *not* derived from the WireGuard endpoint. Getting that wrong produces a configuration that
 * looks entirely plausible and never connects.
 */
@RunWith(AndroidJUnit4::class)
class ImportUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun tunnel(
        name: String,
        problem: String? = null,
        sourceName: String = name,
        endpointHost: String? = "vpn.example.net",
    ) = ImportedTunnel(
        name = name,
        sourceName = sourceName,
        originalText = "[Interface]\n",
        endpointHost = endpointHost,
        problem = problem,
    )

    @Test
    fun everyTunnelInTheArchiveIsOffered() {
        compose.setContent {
            WgTunTheme {
                ImportDialog(
                    result = ImportResult(listOf(tunnel("home"), tunnel("office")), emptyList()),
                    onPick = {},
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("home").assertIsDisplayed()
        compose.onNodeWithText("office").assertIsDisplayed()
    }

    @Test
    fun pickingATunnelReportsIt() {
        var picked: ImportedTunnel? = null
        compose.setContent {
            WgTunTheme {
                ImportDialog(
                    result = ImportResult(listOf(tunnel("home"), tunnel("office")), emptyList()),
                    onPick = { picked = it },
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("office").performClick()
        assertEquals("office", picked?.name)
    }

    @Test
    fun anUnusableTunnelStaysVisibleWithItsReason() {
        // Hiding it would leave the user wondering where their tunnel went.
        compose.setContent {
            WgTunTheme {
                ImportDialog(
                    result = ImportResult(
                        listOf(tunnel("broken", problem = "has no [Peer] section")),
                        emptyList(),
                    ),
                    onPick = {},
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("broken").assertIsDisplayed()
        compose.onNodeWithText("has no [Peer] section").assertIsDisplayed()
    }

    @Test
    fun anUnusableTunnelCannotBePicked() {
        var picked: ImportedTunnel? = null
        compose.setContent {
            WgTunTheme {
                ImportDialog(
                    result = ImportResult(
                        listOf(tunnel("broken", problem = "has no [Peer] section")),
                        emptyList(),
                    ),
                    onPick = { picked = it },
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("broken").performClick()
        assertNull("a broken config must not be selectable", picked)
    }

    @Test
    fun aRenameIsExplained() {
        compose.setContent {
            WgTunTheme {
                ImportDialog(
                    result = ImportResult(
                        listOf(tunnel("mytunnel", sourceName = "my tunnel!")),
                        emptyList(),
                    ),
                    onPick = {},
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("my tunnel!", substring = true).assertIsDisplayed()
    }

    @Test
    fun skippedEntriesAreListed() {
        compose.setContent {
            WgTunTheme {
                ImportDialog(
                    result = ImportResult(listOf(tunnel("home")), listOf("readme.txt (not a .conf)")),
                    onPick = {},
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("readme.txt (not a .conf)").assertIsDisplayed()
    }

    @Test
    fun anEmptyArchiveSaysSo() {
        compose.setContent {
            WgTunTheme {
                ImportDialog(result = ImportResult(emptyList(), emptyList()), onPick = {}, onDismiss = {})
            }
        }
        compose.onNodeWithText("No WireGuard configuration was found in that file.").assertIsDisplayed()
    }

    private val emptyForm = FormState(
        serverUrl = "",
        pathPrefix = "",
        localPort = "51820",
        remoteHost = "127.0.0.1",
        remotePort = "51820",
        udpTimeoutSec = "0",
        rustLog = "info",
    )

    @Test
    fun importingTakesOverTheConfigAndTheName() {
        val applied = emptyForm.applyImported(tunnel("home").copy(originalText = "[Interface]\nX"))

        assertEquals("home", applied.tunnelName)
        assertEquals("[Interface]\nX", applied.wgConfig)
    }

    @Test
    fun theServerFieldIsPrefilledFromTheEndpointHostOnPort443() {
        // The endpoint port is WireGuard's UDP port and says nothing about where wstunnel
        // listens, so 443 is assumed rather than carried over.
        val applied = emptyForm.applyImported(tunnel("home", endpointHost = "vpn.example.net"))

        assertEquals("wss://vpn.example.net:443", applied.serverUrl)
    }

    @Test
    fun anExistingServerEntryIsNeverOverwritten() {
        val applied = emptyForm
            .copy(serverUrl = "wss://chosen.example:8443")
            .applyImported(tunnel("home", endpointHost = "vpn.example.net"))

        assertEquals("wss://chosen.example:8443", applied.serverUrl)
    }

    @Test
    fun theForwardingTargetIsNotDerivedFromTheEndpoint() {
        // The server runs with --restrict-to localhost:51820, so from its side the destination
        // is its own loopback. Deriving it from the public address would look plausible and
        // never work.
        val applied = emptyForm.applyImported(tunnel("home", endpointHost = "vpn.example.net"))

        assertEquals("127.0.0.1", applied.remoteHost)
        assertEquals("51820", applied.remotePort)
    }

    @Test
    fun theImportedTunnelNameIsShownOnTheCard() {
        compose.setContent {
            WgTunTheme {
                WireGuardCard(
                    form = FormState(
                        serverUrl = "wss://example.org:443",
                        pathPrefix = "",
                        localPort = "51820",
                        remoteHost = "127.0.0.1",
                        remotePort = "51820",
                        udpTimeoutSec = "0",
                        rustLog = "info",
                        wgConfig = "[Interface]\n",
                        tunnelName = "home",
                    ),
                    enabled = true,
                    onChange = {},
                )
            }
        }
        compose.onNodeWithTag(TAG_TUNNEL_NAME).assertIsDisplayed()
        compose.onNodeWithText("home").assertIsDisplayed()
    }
}
