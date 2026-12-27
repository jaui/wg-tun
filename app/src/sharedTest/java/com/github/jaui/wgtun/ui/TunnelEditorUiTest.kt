package com.github.jaui.wgtun.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.ui.screen.TunnelEditorScreen
import kotlinx.coroutines.awaitCancellation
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
            Address = 10.44.0.2/32
            PrivateKey = $PRIVATE_KEY

            [Peer]
            AllowedIPs = 10.44.0.0/24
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

    private fun show(
        initial: FormState = FormState.from(PROFILE),
        isNew: Boolean = false,
        confirms: Boolean = true,
    ) {
        compose.setContent {
            var unlocked by remember { mutableStateOf(isNew) }
            var form by remember { mutableStateOf(initial) }
            current = { form }
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menu) {
                TunnelEditorScreen(
                    form = form,
                    isNew = isNew,
                    onChange = { form = it },
                    onCancel = { cancelled = true },
                    onSave = { saved = form },
                    secretsUnlocked = unlocked,
                    onUnlockSecrets = { unlocked = confirms },
                )
            }
        }
    }

    /** Stands in for the menu above selected text, and says what it would offer right now. */
    private val menu = object : TextContextMenuProvider {
        private lateinit var content: TextContextMenuDataProvider
        val offered: List<Any>
            get() = compose.runOnIdle { content.data().components.map { it.key } }

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            content = dataProvider
            awaitCancellation()
        }
    }

    @Test
    fun `an imported config is shown as fields`() {
        show()

        compose.onNodeWithTag(TAG_ADDRESSES).assertExists()
        compose.onNodeWithText("10.44.0.2/32").assertExists()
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

        compose.onNodeWithTag(TAG_ADDRESSES).performTextReplacement("10.44.0.9/32")
        compose.onNodeWithTag(TAG_SAVE).performClick()

        val text = saved!!.toProfile().wgConfigOriginal
        assertTrue(text, text.contains("Address = 10.44.0.9/32"))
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
    fun `there is only one name to type`() {
        // A second field for the interface name carried no decision the profile name had not
        // already made, and next to it was simply read as a duplicate.
        show()

        compose.onNodeWithTag(TAG_TUNNEL_NAME).assertDoesNotExist()
        compose.onNodeWithTag(TAG_PROFILE_NAME).assertExists()
    }

    @Test
    fun `the profile name sets the interface name, sanitised`() {
        // 'ü' passes isLetterOrDigit but not WireGuard's ASCII-only name pattern, and used to get
        // through only to fail at tunnel construction.
        show()

        compose.onNodeWithTag(TAG_PROFILE_NAME).performTextReplacement("Büro Berlin")

        assertEquals("Büro Berlin", current().name)
        assertEquals("BroBerlin", current().tunnelName)
        // And the editor says so, rather than leaving the derivation invisible.
        compose.onNodeWithText("The VPN tunnel will be called \"BroBerlin\".").assertExists()
    }

    @Test
    fun `a long profile name is truncated for the interface`() {
        show()

        compose.onNodeWithTag(TAG_PROFILE_NAME).performTextReplacement("abcdefghijklmnopqrstuv")

        assertEquals("abcdefghijklmno", current().tunnelName)
    }

    @Test
    fun `an empty profile name is refused`() {
        show()

        compose.onNodeWithTag(TAG_PROFILE_NAME).performTextClearance()
        compose.onNodeWithTag(TAG_SAVE).performClick()

        assertEquals(null, saved)
        compose.onNodeWithText("Profile name is empty.").assertIsDisplayed()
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
    fun `without the owner's confirmation neither key nor text is shown`() {
        show(confirms = false)

        compose.onNodeWithTag(TAG_RAW_CONFIG_REVEAL).performScrollTo().performClick()
        compose.onNodeWithTag(TAG_WG_CONFIG).assertDoesNotExist()

        compose.onNodeWithContentDescription("Show key").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Hide key").assertDoesNotExist()
    }

    @Test
    fun `editing the raw text re-derives the fields`() {
        show(FormState.from(PROFILE.copy(wgConfigOriginal = "not a config at all")))

        compose.onNodeWithTag(TAG_RAW_CONFIG_REVEAL).performScrollTo().performClick()
        compose.onNodeWithTag(TAG_WG_CONFIG).performScrollTo().performTextReplacement(CONF)

        assertNotNull(current().wgForm)
        assertEquals("10.44.0.2/32", current().wgForm!!.addresses)
    }

    @Test
    fun `a new profile is titled as one and can be discarded`() {
        show(FormState(), isNew = true)

        compose.onNodeWithText("New tunnel").assertIsDisplayed()
        compose.onNodeWithContentDescription("Discard").performClick()
        assertTrue(cancelled)
    }

    // -- fields that only apply in one mode ----------------------------------------------

    @Test
    fun `listen port and the config MTU are disabled while the transport carries the tunnel`() {
        // WgConfigTransformer drops ListenPort and overrides MTU on every start, so an editable
        // field here would have its value silently discarded. That is also why the empty Listen
        // port field looked odd: Material puts the label inside an empty field, and this one had
        // no business being editable in the first place.
        show()

        compose.onNodeWithText("Listen port").assertExists().assertIsNotEnabled()
        compose.onNodeWithText(
            "Listen port and MTU are set by the transport", substring = true,
        ).assertExists()
    }

    @Test
    fun `a direct profile may set listen port and MTU itself`() {
        show(FormState.from(PROFILE.copy(tunnelEnabled = false)))

        compose.onNodeWithText("Listen port").assertExists().assertIsEnabled()
        compose.onNodeWithText(
            "Listen port and MTU are set by the transport", substring = true,
        ).assertDoesNotExist()
    }

    @Test
    fun `the tunnelled MTU is editable and is the one that gets saved`() {
        // It had a field in the old single-screen UI and lost it in the rewrite, which left the
        // number the README calls out as a throughput trade-off with nowhere to set it.
        show()

        compose.onNodeWithTag(TAG_MTU).performScrollTo().performTextReplacement("1420")
        compose.onNodeWithTag(TAG_SAVE).performClick()

        assertEquals(1420, saved!!.toProfile().mtu)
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

    /** What is painted, as opposed to what the field holds. */
    private fun shownIn(tag: String): String =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    @Test
    fun `passwords for the proxy and the server are never on screen`() {
        show(
            FormState.from(
                PROFILE.copy(
                    serverUrl = "wss://me:server-pw@vpn.example.net:443",
                    httpProxy = "me:proxy-pw@proxy.example:8080",
                )
            )
        )

        val server = shownIn(TAG_SERVER_URL)
        assertTrue(server, "server-pw" !in server && server.endsWith("@vpn.example.net:443"))
        val proxy = shownIn(TAG_HTTP_PROXY)
        assertTrue(proxy, "proxy-pw" !in proxy)
        // Only what is shown changes, not what is saved.
        compose.onNodeWithTag(TAG_SAVE).performClick()
        assertEquals("me:proxy-pw@proxy.example:8080", saved!!.httpProxy)
        assertEquals("wss://me:server-pw@vpn.example.net:443", saved!!.serverUrl)
    }

    private val clipboard = ApplicationProvider.getApplicationContext<Context>()
        .getSystemService(ClipboardManager::class.java)

    private fun clip(): String = clipboard.primaryClip!!.getItemAt(0).text.toString()

    private fun clipIsMarked(): Boolean = clipboard.primaryClip!!.description.extras
        ?.getBoolean("android.content.extra.IS_SENSITIVE") == true

    /** Selects everything in the field, with something harmless in the clipboard. */
    private fun selectAllIn(tag: String) {
        clipboard.setPrimaryClip(ClipData.newPlainText("", "before"))
        val field = compose.onNodeWithTag(tag)
        val focused = field.fetchSemanticsNode().config.getOrElse(SemanticsProperties.Focused) { false }
        if (!focused) field.performScrollTo().performClick()
        val length = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].length
        field.performSemanticsAction(SemanticsActions.SetSelection) { it(0, length, false) }
        compose.waitForIdle()
    }

    /** Copy and paste have keys of their own. Robolectric takes Ctrl+C for a typed "c". */
    private fun press(tag: String, keyCode: Int, meta: Int = 0) {
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(0, 0, action, keyCode, 0, meta)
            compose.onNodeWithTag(tag).performKeyPress(androidx.compose.ui.input.key.KeyEvent(event))
        }
        compose.waitForIdle()
    }

    @Test
    fun `the password behind the dots in the server URL cannot be copied`() {
        val url = "wss://me:server-pw@vpn.example.net:443"
        show(FormState.from(PROFILE.copy(serverUrl = url)))

        selectAllIn(TAG_SERVER_URL)
        assertTrue("${menu.offered}", TextContextMenuKeys.PasteKey in menu.offered)
        assertFalse("${menu.offered}", TextContextMenuKeys.CopyKey in menu.offered)
        assertFalse("${menu.offered}", TextContextMenuKeys.CutKey in menu.offered)

        compose.onNodeWithTag(TAG_SERVER_URL).performSemanticsAction(SemanticsActions.CopyText)
        compose.waitForIdle()
        assertEquals("before", clip())
        for ((key, meta) in listOf(
            KeyEvent.KEYCODE_COPY to 0,
            KeyEvent.KEYCODE_CUT to 0,
            KeyEvent.KEYCODE_C to KeyEvent.META_CTRL_ON,
            KeyEvent.KEYCODE_X to KeyEvent.META_CTRL_ON,
            KeyEvent.KEYCODE_INSERT to KeyEvent.META_CTRL_ON,
            KeyEvent.KEYCODE_FORWARD_DEL to KeyEvent.META_SHIFT_ON,
        )) {
            selectAllIn(TAG_SERVER_URL)
            press(TAG_SERVER_URL, key, meta)
            assertEquals("before", clip())
            assertEquals("cut without a way to get it back", url, current().serverUrl)
        }
    }

    @Test
    fun `a server URL with a password can still be edited and pasted over`() {
        show(FormState.from(PROFILE.copy(serverUrl = "wss://me:server-pw@vpn.example.net:443")))
        val field = compose.onNodeWithTag(TAG_SERVER_URL)

        // The cursor is where it seems to be, dots or not.
        field.performScrollTo().performClick()
        field.performSemanticsAction(SemanticsActions.SetSelection) { it(8, 8, false) }
        field.performTextInput("2")
        assertEquals("wss://me2:server-pw@vpn.example.net:443", current().serverUrl)

        selectAllIn(TAG_SERVER_URL)
        clipboard.setPrimaryClip(ClipData.newPlainText("", "wss://you:other-pw@example.org"))
        press(TAG_SERVER_URL, KeyEvent.KEYCODE_PASTE)
        assertEquals("wss://you:other-pw@example.org", current().serverUrl)
    }

    @Test
    fun `a server URL without a password is copied as ever`() {
        show()
        selectAllIn(TAG_SERVER_URL)
        assertTrue("${menu.offered}", TextContextMenuKeys.CopyKey in menu.offered)

        press(TAG_SERVER_URL, KeyEvent.KEYCODE_COPY)
        assertEquals("wss://vpn.example.net:443", clip())
        assertFalse(clipIsMarked())
    }

    @Test
    fun `keys copied from the editor are marked as secret`() {
        show(isNew = true)
        compose.onNodeWithTag(TAG_RAW_CONFIG_REVEAL).performScrollTo().performClick()
        selectAllIn(TAG_WG_CONFIG)
        press(TAG_WG_CONFIG, KeyEvent.KEYCODE_COPY)
        assertEquals(CONF, clip())
        assertTrue("the raw text", clipIsMarked())

        compose.onNodeWithContentDescription("Show key").performScrollTo().performClick()
        selectAllIn(TAG_PRIVATE_KEY)
        press(TAG_PRIVATE_KEY, KeyEvent.KEYCODE_COPY)
        assertEquals(PRIVATE_KEY, clip())
        assertTrue("the private key", clipIsMarked())
    }

    @Test
    fun `a check that cannot take place is not shown as switched on`() {
        show(FormState.from(PROFILE.copy(serverUrl = "ws://vpn.example.net:80", tlsVerify = true)))

        compose.onNodeWithTag(TAG_TLS_VERIFY).assertIsOff().assertIsNotEnabled()
        compose.onNodeWithText("without encryption", substring = true).assertExists()

        // The choice itself is kept for when there is a certificate again.
        compose.onNodeWithTag(TAG_SERVER_URL).performTextClearance()
        compose.onNodeWithTag(TAG_SERVER_URL).performTextInput("wss://vpn.example.net:443")
        compose.onNodeWithTag(TAG_TLS_VERIFY).assertIsOn().assertIsEnabled()
    }
}
