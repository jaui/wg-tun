package com.github.jaui.wgtun.ui

import com.github.jaui.wgtun.tunnel.TunnelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TunnelStatusTest {

    @Test
    fun `an idle tunnel has nothing to say`() {
        assertNull(tunnelStatus(TunnelState.IDLE, "left over from last time"))
    }

    @Test
    fun `a reason is shown wherever the state alone would mislead`() {
        listOf(
            TunnelState.WS_UP, TunnelState.WG_UP, TunnelState.CONNECTED, TunnelState.DEGRADED,
            TunnelState.BLOCKED, TunnelState.FAILED,
        ).forEach { assertEquals(it.name, "why", tunnelStatus(it, "why")) }
    }

    @Test
    fun `only an answer from the server is called connected`() {
        TunnelState.entries.forEach { state ->
            val says = "Connected" in tunnelStatus(state, null).orEmpty()
            assertEquals(state.name, state == TunnelState.CONNECTED, says)
        }
    }
}
