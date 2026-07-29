package com.github.jaui.wgtun.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.ui.screen.TunnelEditorScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The editor, with the tension it exists to manage: structured fields that re-serialise the
 * config, over a raw text that must not be touched until they are used.
 */
@RunWith(AndroidJUnit4::class)
class TunnelEditorUiTest {

    @get:Rule
    val compose = createComposeRule()

    private companion object {
        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        const val PUBLIC_KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="
        const val SECOND_KEY = "Sd3W1cM3xbCd7WQZaCcAj4t5g6BAsBH1lHNSKcnLKAg="

        /** Deliberately carries a comment and an unusual field order, to have something to lose. */
        val CONF = """
            # my own note
            [Interface]
            Address = 10.10.10.2/32
            PrivateKey = $PRIVATE_KEY

            [Peer]
            AllowedIPs = 10.10.10.0/24
            PublicKey = $PUBLIC_KEY
            Endpoint = vpn.example.net:51820
        """.trimIndent()

        val PROFILE = Profile(
            id = 1,
            name = "home",
            serverUrl = "wss://vpn.example.net:443",
            wgConfigOriginal = CONF,
        )
    }

    private var saved: FormState? = null
    private var cancelled = false
    private lateinit var current: () -> FormState

    private fun show(initial: FormState = FormState.from(PROFILE), isNew: Boolean = false) {
        compose.setContent {
            var form by remember { mutableStateOf(initial) }
            current = { form }
            TunnelEditorScreen(
                form = form,
                isNew = isNew,
                onChange = { form = it },
                onCancel = { cancelled = true },
                onSave = { saved = form },
            )
        }
    }

    @Test
    fun `an imported config is shown as fields`() {
        show()

        compose.onNodeWithTag(TAG_ADDRESSES).assertExists()
        compose.onNodeWithText("10.10.10.2/32").assertExists()
        compose.onNodeWithText(PUBLIC_KEY).assertExists()
        compose.onNodeWithText("vpn.example.net:51820").assertExists()
    }

    @Test
    fun `the derived public key follows the private key`() {
        show()

        // Shown as "Public key (derived)" so it is obvious it is not a second thing to fill in.
        compose.onNodeWithText("Public key (derived)").assertIsDisplayed()

        val derived = current().wgForm!!.publicKey
        assertNotNull(derived)
        compose.onNodeWithText(derived!!).assertIsDisplayed()
    }

    @Test
    fun `an untouched config is saved byte for byte as it was imported`() {
        // The whole reason for the wgFormEdited flag: re-serialising through Config.Builder loses
        // the comment and reorders the fields, and looking at a config must not do that.
        show()

        compose.onNodeWithTag(TAG_SAVE).performClick()

        assertEquals(CONF, saved!!.toProfile().wgConfigOriginal)
    }

    @Test
    fun `editing a field makes the structured form the source of truth`() {
        show()

        compose.onNodeWithTag(TAG_ADDRESSES).performTextReplacement("10.10.10.9/32")
        compose.onNodeWithTag(TAG_SAVE).performClick()

        val text = saved!!.toProfile().wgConfigOriginal
        assertTrue(text, text.contains("Address = 10.10.10.9/32"))
        // The comment is gone, and that is the documented cost of touching a field.
        assertFalse(text, text.contains("my own note"))
        assertTrue(text, text.contains(PUBLIC_KEY))
    }

    @Test
    fun `generating a key replaces the private key`() {
        show()

        val before = current().wgForm!!.privateKey
        compose.onNodeWithTag(TAG_GENERATE_KEY).performClick()

        val after = current().wgForm!!.privateKey
        assertTrue(after != before)
        assertNotNull(current().wgForm!!.publicKey)
    }

    @Test
    fun `save is refused with a reason instead of writing something broken`() {
        show()

        compose.onNodeWithTag(TAG_PEER_PUBLIC_KEY).performTextClearance()
        compose.onNodeWithTag(TAG_SAVE).performClick()

        assertEquals(null, saved)
        compose.onNodeWithText("At least one peer needs a public key.").assertIsDisplayed()
    }

    @Test
    fun `a blank server url is refused`() {
        show()

        compose.onNodeWithTag(TAG_SERVER_URL).performTextClearance()
        compose.onNodeWithTag(TAG_SAVE).performClick()

        assertEquals(null, saved)
        compose.onNodeWithText("Server URL is empty.").assertIsDisplayed()
    }

    @Test
    fun `the tunnel name is filtered to what WireGuard accepts`() {
        // 'ü' passes isLetterOrDigit but not WireGuard's ASCII-only name pattern, and used to get
        // through only to fail at tunnel construction.
        show()

        compose.onNodeWithTag(TAG_TUNNEL_NAME).performTextReplacement("Büro")

        assertEquals("Bro", current().tunnelName)
    }

    @Test
    fun `clearing the tunnel name leaves it empty instead of snapping back`() {
        // It used to run through sanitiseName, whose empty-string fallback is "wgtun". Clearing
        // the field to type a new name put "wgtun" back under the cursor, and whatever was typed
        // next landed after it.
        show()

        compose.onNodeWithTag(TAG_TUNNEL_NAME).performTextClearance()
        assertEquals("", current().tunnelName)

        compose.onNodeWithTag(TAG_TUNNEL_NAME).performTextInput("office")
        assertEquals("office", current().tunnelName)
    }

    @Test
    fun `an empty tunnel name is refused rather than silently named wgtun`() {
        show()

        compose.onNodeWithTag(TAG_TUNNEL_NAME).performTextClearance()
        compose.onNodeWithTag(TAG_SAVE).performClick()

        assertEquals(null, saved)
        compose.onNodeWithText("Tunnel name is empty.").assertIsDisplayed()
    }

    @Test
    fun `an unparseable config falls back to raw editing`() {
        show(FormState.from(PROFILE.copy(wgConfigOriginal = "not a config at all")))

        compose.onNodeWithText(
            "This config could not be parsed into fields. Edit it as text below — it is kept " +
                "exactly as it is until you do.",
        ).assertIsDisplayed()
        // No structured fields to mislead anyone with.
        compose.onNodeWithTag(TAG_ADDRESSES).assertDoesNotExist()
    }

    @Test
    fun `the raw config is hidden until asked for`() {
        show()

        compose.onNodeWithTag(TAG_WG_CONFIG).assertDoesNotExist()
        compose.onNodeWithTag(TAG_RAW_CONFIG_REVEAL).performScrollTo().performClick()
        compose.onNodeWithTag(TAG_WG_CONFIG).assertExists()
    }

    @Test
    fun `editing the raw text re-derives the fields`() {
        show(FormState.from(PROFILE.copy(wgConfigOriginal = "not a config at all")))

        compose.onNodeWithTag(TAG_RAW_CONFIG_REVEAL).performScrollTo().performClick()
        compose.onNodeWithTag(TAG_WG_CONFIG).performScrollTo().performTextReplacement(CONF)

        assertNotNull(current().wgForm)
        assertEquals("10.10.10.2/32", current().wgForm!!.addresses)
    }

    @Test
    fun `a new profile is titled as one and can be discarded`() {
        show(FormState(), isNew = true)

        compose.onNodeWithText("New tunnel").assertIsDisplayed()
        compose.onNodeWithContentDescription("Discard").performClick()
        assertTrue(cancelled)
    }

    // -- direct mode --------------------------------------------------------------------

    @Test
    fun `turning the transport off disables its settings without hiding them`() {
        // Hiding them looked like deletion. They stay on screen, greyed out, with the reason.
        show()

        compose.onNodeWithTag(TAG_TUNNEL_ENABLED).performScrollTo().performClick()

        compose.onNodeWithTag(TAG_SERVER_URL).assertExists().assertIsNotEnabled()
        compose.onNodeWithTag(TAG_PATH_PREFIX).assertExists().assertIsNotEnabled()
        compose.onNodeWithTag(TAG_LOCAL_PORT).assertExists().assertIsNotEnabled()
        // The switch itself stays live, or there would be no way back.
        compose.onNodeWithTag(TAG_TUNNEL_ENABLED).assertIsEnabled()
        compose.onNodeWithText("Tunnel off", substring = true).assertExists()
    }

    @Test
    fun `a server url survives the transport being switched off and on`() {
        // The complaint that prompted this: values that vanish look gone.
        show()

        compose.onNodeWithTag(TAG_TUNNEL_ENABLED).performScrollTo().performClick()
        compose.onNodeWithTag(TAG_TUNNEL_ENABLED).performClick()

        assertEquals("wss://vpn.example.net:443", current().serverUrl)
        compose.onNodeWithTag(TAG_SERVER_URL).assertIsEnabled()
    }

    @Test
    fun `a direct profile saves without a server url`() {
        // Required only while the transport is on -- otherwise there is nothing to connect to.
        show(FormState.from(PROFILE.copy(serverUrl = "", tunnelEnabled = false)))

        compose.onNodeWithTag(TAG_SAVE).performClick()

        assertEquals(false, saved!!.tunnelEnabled)
    }

    @Test
    fun `a direct profile accepts more than one peer`() {
        val twoPeers = PROFILE.copy(
            tunnelEnabled = false,
            wgConfigOriginal = CONF + "\n\n[Peer]\nPublicKey = $SECOND_KEY\nAllowedIPs = 10.0.0.0/8",
        )
        show(FormState.from(twoPeers))

        compose.onNodeWithTag(TAG_SAVE).performClick()

        assertEquals(2, saved!!.wgForm!!.configuredPeers)
    }

    @Test
    fun `the transport cannot be turned on for a multi peer config`() {
        // WgConfigTransformer would refuse it at start time; refusing it here says why, at the
        // moment the user could still do something about it.
        val twoPeers = PROFILE.copy(
            tunnelEnabled = false,
            wgConfigOriginal = CONF + "\n\n[Peer]\nPublicKey = $SECOND_KEY\nAllowedIPs = 10.0.0.0/8",
        )
        show(FormState.from(twoPeers))

        compose.onNodeWithTag(TAG_TUNNEL_ENABLED).performScrollTo().performClick()

        assertEquals(false, current().tunnelEnabled)
        compose.onNodeWithText(
            "Not possible with 2 peers", substring = true,
        ).assertExists()
    }

    @Test
    fun `the wstunnel card is editable here`() {
        show()

        compose.onNodeWithTag(TAG_SERVER_URL).performTextClearance()
        compose.onNodeWithTag(TAG_SERVER_URL).performTextInput("wss://other:443")

        assertEquals("wss://other:443", current().serverUrl)
    }
}
