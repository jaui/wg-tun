package com.github.jaui.wgtun.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.ImportedTunnel
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The WireGuard card's handling of the config, which contains the tunnel's private key.
 *
 * The key used to sit in a plain text field the moment a `.zip` was imported — visible to anyone
 * glancing at the screen and to any screenshot. These tests pin that it stays behind an explicit
 * request, and in particular that a *later* import re-hides it.
 */
@RunWith(AndroidJUnit4::class)
class WireGuardCardUiTest {

    @get:Rule
    val compose = createComposeRule()

    private companion object {
        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        val CONFIG = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.10.10.2/32

            [Peer]
            PublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=
            AllowedIPs = 0.0.0.0/0
            Endpoint = vpn.example.net:51820
        """.trimIndent()
    }

    /** Renders the card over real state, so an import is exercised the way MainScreen does it. */
    private fun setContent(initial: FormState): () -> Unit {
        var importNow: (() -> Unit)? = null
        compose.setContent {
            WgTunTheme {
                var form by remember { mutableStateOf(initial) }
                importNow = {
                    form = form.applyImported(
                        ImportedTunnel(
                            name = "home",
                            sourceName = "home.conf",
                            originalText = CONFIG,
                            endpointHost = "vpn.example.net",
                            problem = null,
                        )
                    )
                }
                WireGuardCard(form = form, enabled = true, onChange = { form = it })
            }
        }
        return { importNow!!() }
    }

    private fun assertKeyHidden() {
        val onScreen = compose.onAllNodes(hasText(PRIVATE_KEY, substring = true))
        assertTrue("the private key is on screen", onScreen.fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun aStoredConfigIsSummarisedRatherThanShown() {
        setContent(FormState(wgConfig = CONFIG))

        assertKeyHidden()
        compose.onNodeWithText("The private key stays hidden", substring = true).assertIsDisplayed()
        compose.onNodeWithTag(TAG_WG_CONFIG_REVEAL).assertIsDisplayed()
    }

    @Test
    fun theKeyAppearsOnlyAfterAskingForIt() {
        setContent(FormState(wgConfig = CONFIG))

        compose.onNodeWithTag(TAG_WG_CONFIG_REVEAL).performClick()

        compose.onNodeWithTag(TAG_WG_CONFIG).assertIsDisplayed()
        assertTrue(
            "the key should be on screen after Show",
            compose.onAllNodes(hasText(PRIVATE_KEY, substring = true)).fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun hidingItAgainPutsTheFieldAway() {
        setContent(FormState(wgConfig = CONFIG))

        compose.onNodeWithTag(TAG_WG_CONFIG_REVEAL).performClick()
        compose.onNodeWithTag(TAG_WG_CONFIG_REVEAL).performClick()

        assertKeyHidden()
    }

    @Test
    fun anImportIntoARevealedCardHidesTheNewKey() {
        // The regression this whole change is about: the field was open, an import dropped a
        // fresh private key straight into it, and nothing closed it again.
        val importNow = setContent(FormState())
        compose.onNodeWithTag(TAG_WG_CONFIG_REVEAL).performClick()

        compose.runOnUiThread { importNow() }
        compose.waitForIdle()

        assertKeyHidden()
    }

    @Test
    fun typingDoesNotCollapseTheFieldUnderTheUser() {
        setContent(FormState())
        compose.onNodeWithTag(TAG_WG_CONFIG_REVEAL).performClick()

        compose.onNodeWithTag(TAG_WG_CONFIG).performTextInput("[Interface]")

        compose.onNodeWithTag(TAG_WG_CONFIG).assertIsDisplayed()
    }

    @Test
    fun anEmptyCardSaysWhatThatMeansWithoutOpeningTheField() {
        setContent(FormState())

        compose.onNodeWithText("No config: acting as transport only.").assertIsDisplayed()
        compose.onNodeWithText("Edit", substring = true).assertIsDisplayed()
    }
}
