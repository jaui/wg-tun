package com.github.jaui.wgtun.service

import com.github.jaui.wgtun.tunnel.TunnelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sentence on the ongoing notification.
 *
 * It claimed "running through wstunnel" for every connection, including profiles that bypass
 * wstunnel entirely — reported from a device, where the quick-settings tile said the right thing
 * and the notification did not. The tile was only right by accident: its wording is generic.
 */
class TunnelNotificationTest {

    private fun text(state: TunnelState, tunnelled: Boolean = true, error: String? = null) =
        TunnelNotification.statusText(state, tunnelled, error)

    @Test
    fun `a tunnelled connection says so`() {
        assertEquals(
            "Connected - WireGuard running through wstunnel",
            text(TunnelState.CONNECTED, tunnelled = true),
        )
    }

    @Test
    fun `a direct connection does not claim a transport it never started`() {
        assertEquals(
            "Connected - WireGuard direct, wstunnel bypassed",
            text(TunnelState.CONNECTED, tunnelled = false),
        )
    }

    @Test
    fun `an interface nobody has answered on is not called connected`() {
        TunnelState.entries.filter { it != TunnelState.CONNECTED && it != TunnelState.IDLE }.forEach {
            assertFalse(it.name, "onnected" in text(it, tunnelled = true))
            assertFalse(it.name, "onnected" in text(it, tunnelled = false))
        }
    }

    @Test
    fun `starting a direct profile does not mention a wstunnel server`() {
        assertTrue(text(TunnelState.STARTING, tunnelled = true).contains("wstunnel"))
        assertFalse(text(TunnelState.STARTING, tunnelled = false).contains("wstunnel"))
    }

    @Test
    fun `no state claims wstunnel is in use for a direct profile`() {
        // Naming wstunnel is fine and wanted — "wstunnel bypassed" is the whole point. What must
        // not happen is claiming it is carrying the connection.
        //
        // DEGRADED and WS_UP are excepted because neither is reachable without a transport: a
        // profile that never started wstunnel has none to lose and none to offer.
        val claims = listOf("through wstunnel", "wstunnel server")

        TunnelState.entries
            .filter { it != TunnelState.DEGRADED && it != TunnelState.WS_UP }
            .forEach { state ->
                val line = text(state, tunnelled = false)
                claims.forEach { claim ->
                    assertFalse("$state says: $line", line.contains(claim))
                }
            }
    }

    @Test
    fun `a failure shows its reason rather than the word Failed`() {
        assertEquals("no route to host", text(TunnelState.FAILED, error = "no route to host"))
        assertEquals("Failed", text(TunnelState.FAILED, error = null))
    }

    @Test
    fun `transport-only mode is described the same either way`() {
        // WS_UP is only reachable with a transport, so the flag makes no difference here.
        assertEquals(text(TunnelState.WS_UP, tunnelled = true), text(TunnelState.WS_UP, false))
    }

    @Test
    fun `a transport that cannot get through does not read as connected`() {
        assertEquals("certificate", text(TunnelState.WG_UP, error = "certificate"))
        assertEquals("certificate", text(TunnelState.WS_UP, error = "certificate"))
        assertEquals("refused", text(TunnelState.DEGRADED, error = "refused"))
    }

    @Test
    fun `a block says that traffic is held back and what ends it`() {
        val line = text(TunnelState.BLOCKED)
        assertTrue(line, line.contains("blocked") && line.contains("switch it off"))
        assertEquals("the reason", text(TunnelState.BLOCKED, error = "the reason"))
    }
}
