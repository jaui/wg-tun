package com.github.jaui.wgtun.tunnel

import com.wireguard.android.backend.Tunnel
import org.junit.Assert.assertEquals
import org.junit.Test

/** Telling a VPN that Android took away from one that was switched off. */
class WgTunnelTest {

    private var lost = 0
    private val tunnel = WgTunnel("test") { lost++ }

    @Test
    fun `going down on its own is reported`() {
        tunnel.onStateChange(Tunnel.State.UP)
        tunnel.onStateChange(Tunnel.State.DOWN)
        assertEquals(1, lost)
    }

    @Test
    fun `going down on request is not`() {
        tunnel.onStateChange(Tunnel.State.UP)
        tunnel.expectDown()
        tunnel.onStateChange(Tunnel.State.DOWN)
        assertEquals(0, lost)
    }

    @Test
    fun `a tunnel that never came up cannot be lost`() {
        tunnel.onStateChange(Tunnel.State.DOWN)
        assertEquals(0, lost)
    }
}
