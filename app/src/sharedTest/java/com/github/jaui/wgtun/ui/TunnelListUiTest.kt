package com.github.jaui.wgtun.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.ui.screen.TunnelListScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The list screen's behaviour, not its looks: what a tap does, when the selection bar appears,
 * which profiles a delete would take.
 *
 * Lives in src/sharedTest, so it runs both on the JVM under Robolectric and on a device.
 */
@RunWith(AndroidJUnit4::class)
class TunnelListUiTest {

    @get:Rule
    val compose = createComposeRule()

    private companion object {
        val HOME = Profile(id = 1, name = "home", serverUrl = "wss://a.b:443")
        val WORK = Profile(id = 2, name = "work", serverUrl = "wss://c.d:443")
    }

    private var opened: Long? = null
    private var deleted = false
    private var exported: List<Profile> = emptyList()
    private var toggled: Pair<Profile, Boolean>? = null

    private fun show(
        profiles: List<Profile> = listOf(HOME, WORK),
        runningProfileId: Long? = null,
        state: TunnelState = TunnelState.IDLE,
        lastError: String? = null,
    ) {
        compose.setContent {
            // Selection is real state, not a stub: the whole point of the action mode is that a
            // long press changes what the bar and the rows do.
            var selection by remember { mutableStateOf(emptySet<Long>()) }

            TunnelListScreen(
                profiles = profiles,
                runningProfileId = runningProfileId,
                state = state,
                lastError = lastError,
                selection = selection,
                onOpen = { opened = it },
                onToggleSelection = { id ->
                    selection = if (id in selection) selection - id else selection + id
                },
                onSelectAll = { selection = profiles.map(Profile::id).toSet() },
                onClearSelection = { selection = emptySet() },
                onDeleteSelected = { deleted = true },
                onExport = { exported = it },
                onSetTunnelState = { profile, up -> toggled = profile to up },
                onAdd = {},
                onOpenLog = {},
                onOpenSettings = {},
            )
        }
    }

    @Test
    fun `an empty list shows the placeholder and no rows`() {
        show(profiles = emptyList())

        compose.onNodeWithTag(TAG_EMPTY_STATE).assertIsDisplayed()
        compose.onNodeWithTag(TAG_TUNNEL_LIST).assertDoesNotExist()
        // The way out of the empty state has to stay reachable.
        compose.onNodeWithTag(TAG_ADD_FAB).assertIsDisplayed()
    }

    @Test
    fun `each profile gets a row with a switch`() {
        show()

        compose.onNodeWithText("home").assertIsDisplayed()
        compose.onNodeWithText("work").assertIsDisplayed()
        compose.onNodeWithTag(tagTunnelSwitch(1)).assertIsOff()
        compose.onNodeWithTag(tagTunnelSwitch(2)).assertIsOff()
    }

    @Test
    fun `only the active profile's switch is on`() {
        // One tunnel at a time is not a policy: GoBackend tears one down before starting another.
        show(runningProfileId = 2, state = TunnelState.WG_UP)

        compose.onNodeWithTag(tagTunnelSwitch(1)).assertIsOff()
        compose.onNodeWithTag(tagTunnelSwitch(2)).assertIsOn()
    }

    @Test
    fun `tapping a row opens it`() {
        show()

        compose.onNodeWithTag(tagTunnelRow(2)).performClick()

        assertEquals(2L, opened)
    }

    @Test
    fun `the switch reports which way it was moved`() {
        show()

        compose.onNodeWithTag(tagTunnelSwitch(1)).performClick()

        assertEquals(HOME to true, toggled)
    }

    @Test
    fun `the switch is disabled while a start or stop is in flight`() {
        // A second toggle would queue an intent contradicting the one already running.
        show(runningProfileId = 1, state = TunnelState.STARTING)

        compose.onNodeWithTag(tagTunnelSwitch(1)).performClick()

        assertEquals(null, toggled)
    }

    @Test
    fun `the running profile's row says what it is doing`() {
        // WireGuard's row only knows on and off; wg-tun has states in between that belong where
        // the user is looking rather than only in the log.
        show(runningProfileId = 1, state = TunnelState.DEGRADED)

        compose.onNodeWithText("Transport lost, reconnecting…").assertIsDisplayed()
    }

    @Test
    fun `a failure shows its reason on the row`() {
        show(runningProfileId = 1, state = TunnelState.FAILED, lastError = "no route to host")

        compose.onNodeWithText("no route to host").assertIsDisplayed()
    }

    @Test
    fun `a long press opens the selection bar and hides the FAB`() {
        show()

        compose.onNodeWithTag(tagTunnelRow(1)).performTouchInput { longClick() }

        compose.onNodeWithText("1 selected").assertIsDisplayed()
        compose.onNodeWithTag(TAG_ADD_FAB).assertDoesNotExist()
    }

    @Test
    fun `tapping a row while selecting extends the selection instead of opening it`() {
        show()

        compose.onNodeWithTag(tagTunnelRow(1)).performTouchInput { longClick() }
        compose.onNodeWithTag(tagTunnelRow(2)).performClick()

        compose.onNodeWithText("2 selected").assertIsDisplayed()
        assertEquals(null, opened)
    }

    @Test
    fun `select all takes every profile`() {
        show()

        compose.onNodeWithTag(tagTunnelRow(1)).performTouchInput { longClick() }
        compose.onNodeWithTag(TAG_SELECT_ALL).performClick()

        compose.onNodeWithText("2 selected").assertIsDisplayed()
    }

    @Test
    fun `deleting asks first`() {
        show()

        compose.onNodeWithTag(tagTunnelRow(1)).performTouchInput { longClick() }
        compose.onNodeWithTag(TAG_DELETE_SELECTED).performClick()

        assertEquals(false, deleted)
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        assertEquals(true, deleted)
    }

    @Test
    fun `exporting a selection passes exactly the selected profiles`() {
        show()

        compose.onNodeWithTag(tagTunnelRow(2)).performTouchInput { longClick() }
        compose.onNodeWithTag(TAG_EXPORT_SELECTED).performClick()

        assertEquals(listOf(WORK), exported)
    }

    @Test
    fun `export all passes every profile`() {
        show()

        compose.onNodeWithTag(TAG_OVERFLOW).performClick()
        compose.onNodeWithTag(TAG_EXPORT_ALL).performClick()

        assertEquals(listOf(HOME, WORK), exported)
    }

    @Test
    fun `a direct profile says so instead of leaving the row bare`() {
        show(profiles = listOf(HOME.copy(tunnelEnabled = false)))

        compose.onNodeWithText("Direct — bypasses wstunnel").assertIsDisplayed()
    }

    @Test
    fun `a connection that carries nothing does not read as connected`() {
        show(runningProfileId = 1, state = TunnelState.WG_UP, lastError = "certificate trouble")

        compose.onNodeWithText("certificate trouble").assertIsDisplayed()
        compose.onNodeWithText("Connected").assertDoesNotExist()
    }

    @Test
    fun `a blocked tunnel can be switched off`() {
        show(runningProfileId = 1, state = TunnelState.BLOCKED)

        compose.onNodeWithTag(tagTunnelSwitch(1)).assertIsOn().performClick()

        assertEquals(HOME to false, toggled)
    }
}
