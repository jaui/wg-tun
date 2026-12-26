package com.github.jaui.wgtun.service

import com.github.jaui.wgtun.tunnel.TunnelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TileActionTest {

    private var asked = false

    private fun tap(
        state: TunnelState,
        managesWireGuard: Boolean? = true,
        isLocked: Boolean = false,
        consent: Boolean = true,
    ) = TileAction.of(state, managesWireGuard, isLocked) {
        asked = true
        consent
    }

    private val active =
        listOf(TunnelState.WS_UP, TunnelState.WG_UP, TunnelState.DEGRADED, TunnelState.BLOCKED)

    @Test
    fun `a running tunnel is stopped`() {
        active.forEach { assertEquals(it.name, TileAction.STOP, tap(it)) }
    }

    @Test
    fun `switching off takes the owner when the device is locked`() {
        active.forEach {
            assertEquals(it.name, TileAction.UNLOCK_THEN_STOP, tap(it, isLocked = true))
        }
    }

    @Test
    fun `switching on works from the lock screen`() {
        assertEquals(TileAction.START, tap(TunnelState.IDLE, isLocked = true))
        assertEquals(TileAction.START, tap(TunnelState.FAILED, isLocked = true))
    }

    @Test
    fun `the VPN permission is not touched when it is not needed`() {
        // Asking is not free: Android hands over the VPN slot on the spot, which cuts off the
        // very app a transport-only profile is there for.
        assertEquals(TileAction.START, tap(TunnelState.IDLE, managesWireGuard = false, consent = false))
        assertEquals(TileAction.STOP, tap(TunnelState.WS_UP, managesWireGuard = false))
        assertEquals(TileAction.STOP, tap(TunnelState.WG_UP, managesWireGuard = true))
        assertFalse(asked)
    }

    @Test
    fun `without permission or without a profile the app has to help`() {
        assertEquals(TileAction.OPEN_APP, tap(TunnelState.IDLE, consent = false))
        assertEquals(TileAction.OPEN_APP, tap(TunnelState.IDLE, managesWireGuard = null))
    }

    @Test
    fun `a tunnel in transition is left alone`() {
        assertEquals(TileAction.NONE, tap(TunnelState.STARTING))
        assertEquals(TileAction.NONE, tap(TunnelState.STOPPING))
    }
}
