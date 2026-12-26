package com.github.jaui.wgtun.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.ConfigExporter
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.ui.screen.TunnelDetailScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The read-only view: what it shows, and — for the three secrets — what it does not.
 *
 * Assertions are `assertExists` rather than `assertIsDisplayed` for anything below the first
 * card. The screen is a scrolling column and the test device's viewport is short; "the card
 * renders this" is the claim, not "it happens to fit on screen at this size".
 */
@RunWith(AndroidJUnit4::class)
class TunnelDetailUiTest {

    @get:Rule
    val compose = createComposeRule()

    private companion object {
        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        const val PUBLIC_KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="
        const val PRESHARED_KEY = "Sd3W1cM3xbCd7WQZaCcAj4t5g6BAsBH1lHNSKcnLKAg="

        val CONF = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.44.0.2/32
            DNS = 192.168.77.53
            MTU = 1280

            [Peer]
            PublicKey = $PUBLIC_KEY
            PresharedKey = $PRESHARED_KEY
            AllowedIPs = 10.44.0.0/24
            Endpoint = vpn.example.net:51820
            PersistentKeepalive = 25
        """.trimIndent()

        val PROFILE = Profile(
            id = 1,
            name = "home",
            serverUrl = "wss://vpn.example.net:443",
            pathPrefix = "s3cr3t",
            tunnelName = "home",
            wgConfigOriginal = CONF,
        )
    }

    private var edited = false
    private var qrRequested = false
    private var deleted = false
    private var unlockRequests = 0

    private fun show(
        profile: Profile = PROFILE,
        state: TunnelState = TunnelState.IDLE,
        statistics: List<PeerStatistics> = emptyList(),
        confirms: Boolean = true,
        lastError: String? = null,
    ) {
        compose.setContent {
            var unlocked by remember { mutableStateOf(false) }
            TunnelDetailScreen(
                profile = profile,
                isActive = state.isActive,
                isBusy = state.isBusy,
                state = state,
                lastError = lastError,
                statistics = statistics,
                onBack = {},
                onEdit = { edited = true },
                onSetTunnelState = {},
                onShowQrCode = { qrRequested = true },
                onExport = {},
                onDelete = { deleted = true },
                secretsUnlocked = unlocked,
                onUnlockSecrets = {
                    unlockRequests++
                    unlocked = confirms
                },
            )
        }
    }

    @Test
    fun `the interface card shows what the config says`() {
        show()

        // The tunnel name has moved to the transport card; the profile name stays here.
        compose.onNodeWithText("Name").assertIsDisplayed()
        compose.onNodeWithText(PUBLIC_KEY).assertExists()
        compose.onNodeWithText("10.44.0.2/32").assertExists()
        compose.onNodeWithText("192.168.77.53").assertExists()
        // Twice: the config's own MTU in the Interface card, and the tunnelled one in the
        // wstunnel card -- which is the value that actually applies.
        compose.onAllNodesWithText("1280").assertCountEquals(2)
        compose.onNodeWithText("MTU (tunnelled)").assertExists()
    }

    @Test
    fun `the private key never appears`() {
        // It is in the stored config and in the export, but there is no reason to put it on a
        // screen somebody might be holding in public.
        show()

        compose.onNodeWithText(PRIVATE_KEY).assertDoesNotExist()
    }

    @Test
    fun `the pre-shared key is acknowledged but not shown`() {
        show()

        compose.onNodeWithText("enabled").assertExists()
        compose.onNodeWithText(PRESHARED_KEY).assertDoesNotExist()
    }

    @Test
    fun `the path prefix is masked`() {
        show()

        compose.onNodeWithText("s3cr3t").assertDoesNotExist()
        compose.onNodeWithText("••••••").assertExists()
    }

    @Test
    fun `the wstunnel card is a section of its own`() {
        show()

        compose.onNodeWithText("wss://vpn.example.net:443").assertExists()
        // Twice by default: the local listener and the forwarding target are both loopback, and
        // showing them separately is the point -- they are independent settings that happen to
        // agree, and conflating them is exactly the mistake the card exists to prevent.
        compose.onNodeWithText("Local listener").assertExists()
        compose.onNodeWithText("Forwards to").assertExists()
        compose.onAllNodesWithText("127.0.0.1:51820").assertCountEquals(2)
    }

    @Test
    fun `the peer card shows the endpoint and allowed IPs`() {
        show()

        compose.onNodeWithText("Peer").assertExists()
        compose.onNodeWithText("vpn.example.net:51820").assertExists()
        compose.onNodeWithText("10.44.0.0/24").assertExists()
        compose.onNodeWithText("every 25 s").assertExists()
    }

    @Test
    fun `an unparseable config says so instead of showing empty fields`() {
        show(PROFILE.copy(wgConfigOriginal = "this is not a config"))

        compose.onNodeWithText(
            "The stored config could not be parsed. It is kept verbatim and can still be " +
                "exported — open the editor to see the raw text.",
        ).assertExists()
        compose.onNodeWithText(PUBLIC_KEY).assertDoesNotExist()
    }

    @Test
    fun `a transport-only profile explains what to point at it`() {
        show(PROFILE.copy(wgConfigOriginal = ""))

        compose.onNodeWithText(
            "No WireGuard config: this profile only provides the transport. Point the official " +
                "WireGuard app at 127.0.0.1:51820 and set MTU 1280.",
        ).assertExists()
    }

    @Test
    fun `a direct profile keeps its wstunnel card, greyed out with a reason`() {
        // Hiding it made the settings look deleted: there was no way to see that a server URL
        // had survived the switch short of switching it back on.
        show(PROFILE.copy(tunnelEnabled = false))

        compose.onNodeWithText("wstunnel").assertExists()
        compose.onNodeWithText("wss://vpn.example.net:443").assertExists()
        compose.onNodeWithText("Local listener").assertExists()
        compose.onNodeWithText(
            "Tunnel off — WireGuard connects straight to its own endpoint. These settings are " +
                "kept but not used.",
        ).assertExists()
    }

    @Test
    fun `there is only one name on screen`() {
        // The interface name is derived from the profile name, so showing it separately would be
        // a second copy of the same thing.
        show()

        compose.onNodeWithText("Tunnel name").assertDoesNotExist()
        compose.onNodeWithText("Name").assertExists()
        // Twice, and both are the profile name: the app bar title and the Interface card's field.
        compose.onAllNodesWithText("home").assertCountEquals(2)
    }

    // -- the configuration as text --------------------------------------------------------

    @Test
    fun `the configuration is on the preview, collapsed`() {
        show()

        compose.onNodeWithTag(TAG_DETAIL_CONFIG).assertDoesNotExist()
        compose.onNodeWithText(PRIVATE_KEY).assertDoesNotExist()

        compose.onNodeWithTag(TAG_DETAIL_CONFIG_REVEAL).performScrollTo().performClick()

        compose.onNodeWithTag(TAG_DETAIL_CONFIG).assertExists()
    }

    @Test
    fun `showing it takes the owner, once per visit`() {
        show()
        val reveal = compose.onNodeWithTag(TAG_DETAIL_CONFIG_REVEAL)

        reveal.performScrollTo().performClick()
        reveal.performScrollTo().performClick()
        compose.onNodeWithTag(TAG_DETAIL_CONFIG).assertDoesNotExist()
        reveal.performScrollTo().performClick()

        compose.onNodeWithTag(TAG_DETAIL_CONFIG).assertExists()
        assertEquals(1, unlockRequests)
    }

    @Test
    fun `without the owner's confirmation it stays hidden`() {
        show(confirms = false)

        compose.onNodeWithTag(TAG_DETAIL_CONFIG_REVEAL).performScrollTo().performClick()

        assertEquals(1, unlockRequests)
        compose.onNodeWithTag(TAG_DETAIL_CONFIG).assertDoesNotExist()
        compose.onNodeWithContentDescription("Copy configuration").assertDoesNotExist()
    }

    @Test
    fun `the revealed text is what an export would contain`() {
        // The export text, not the stored .conf: it is what a QR code or a shared file holds,
        // wstunnel comment block and all, which makes the format checkable rather than trusted.
        show()

        compose.onNodeWithTag(TAG_DETAIL_CONFIG_REVEAL).performScrollTo().performClick()

        compose.onNodeWithText(ConfigExporter.toConfText(PROFILE)).assertExists()
        compose.onNodeWithText("# [WSTunnel]", substring = true).assertExists()
        compose.onNodeWithText(PRIVATE_KEY, substring = true).assertExists()
    }

    @Test
    fun `a tunnelled profile has no such notice`() {
        show()

        compose.onNodeWithText("Tunnel off", substring = true).assertDoesNotExist()
    }

    // -- live counters ------------------------------------------------------------------

    @Test
    fun `an idle profile shows no counters at all`() {
        // Stale numbers from a tunnel that is not running would read as a running one.
        show()

        compose.onNodeWithTag(TAG_PEER_HANDSHAKE).assertDoesNotExist()
        compose.onNodeWithTag(TAG_PEER_TRANSFER).assertDoesNotExist()
    }

    @Test
    fun `a running tunnel shows the handshake and the transfer`() {
        // The single question the detail screen exists to answer on a live tunnel: an interface
        // can be up and carrying nothing, and only the handshake time tells the two apart.
        show(
            state = TunnelState.WG_UP,
            statistics = listOf(
                PeerStatistics(
                    publicKey = PUBLIC_KEY,
                    rxBytes = 4L * 1024 * 1024,
                    txBytes = 812 * 1024,
                    latestHandshakeEpochMillis = System.currentTimeMillis() - 20_000,
                )
            ),
        )

        compose.onNodeWithTag(TAG_PEER_HANDSHAKE).assertExists()
        compose.onNodeWithText("20 seconds ago").assertExists()
        compose.onNodeWithText("↓ 4.0 MiB   ↑ 812 KiB").assertExists()
    }

    @Test
    fun `a peer that never handshaked says so plainly`() {
        show(
            state = TunnelState.WG_UP,
            statistics = listOf(
                PeerStatistics(
                    publicKey = PUBLIC_KEY,
                    rxBytes = 0,
                    txBytes = 148,
                    latestHandshakeEpochMillis = 0,
                )
            ),
        )

        compose.onNodeWithText("never — nothing is getting through to this peer").assertExists()
    }

    @Test
    fun `counters for a peer that is not in this config are ignored`() {
        // Matched by public key, because the backend reports peers in its own order.
        show(
            state = TunnelState.WG_UP,
            statistics = listOf(
                PeerStatistics(
                    publicKey = "Sd3W1cM3xbCd7WQZaCcAj4t5g6BAsBH1lHNSKcnLKAg=",
                    rxBytes = 999,
                    txBytes = 999,
                    latestHandshakeEpochMillis = System.currentTimeMillis(),
                )
            ),
        )

        compose.onNodeWithTag(TAG_PEER_HANDSHAKE).assertDoesNotExist()
    }

    @Test
    fun `edit and the overflow actions report through`() {
        show()

        compose.onNodeWithTag(TAG_DETAIL_EDIT).performClick()
        assertTrue(edited)

        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithTag(TAG_DETAIL_QR).performClick()
        assertTrue(qrRequested)
    }

    @Test
    fun `deleting asks first`() {
        show()

        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithTag(TAG_DETAIL_DELETE).performClick()

        assertEquals(false, deleted)
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        assertEquals(true, deleted)
    }

    @Test
    fun `a failed start says why, right where it was attempted`() {
        // After an import this is the screen the user is on, and the switch just jumped back.
        show(state = TunnelState.FAILED, lastError = "Local port 51820 is already in use")

        compose.onNodeWithText("Local port 51820 is already in use").assertIsDisplayed()
    }

    @Test
    fun `a profile that is not running has no status line`() {
        show()
        compose.onNodeWithTag(TAG_DETAIL_STATUS).assertDoesNotExist()
    }

    @Test
    fun `a peer nothing was sent to yet is not called broken`() {
        // Without a keepalive there is no handshake before the first packet.
        show(
            state = TunnelState.WG_UP,
            statistics = listOf(PeerStatistics(PUBLIC_KEY, 0, 0, latestHandshakeEpochMillis = 0)),
        )

        compose.onNodeWithText("never — nothing was sent to this peer yet").assertExists()
        compose.onNodeWithText("Waiting for the server…").assertExists()
    }

    @Test
    fun `credentials in the server URL are not shown`() {
        show(PROFILE.copy(serverUrl = "wss://me:s3cr3t-pw@vpn.example.net:443"))

        compose.onAllNodesWithText("s3cr3t-pw", substring = true).assertCountEquals(0)
        compose.onNodeWithText("wss://<hidden>@vpn.example.net:443").assertExists()
    }
}
