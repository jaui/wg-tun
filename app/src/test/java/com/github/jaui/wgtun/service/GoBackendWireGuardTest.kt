package com.github.jaui.wgtun.service

import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.github.jaui.wgtun.tunnel.TunnelException
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * The moments in which Android's VPN service comes and goes, which `GoBackend` does not wait for.
 *
 * The fake follows what `GoBackend` and its service do, step by step: stopping a tunnel only asks
 * the service to end, and a service that ends takes along whatever is up by then.
 */
class GoBackendWireGuardTest {

    private companion object {
        // Freshly generated throwaway keys -- these guard the form, not a real tunnel.
        val DIRECT = Profile(
            name = "direct",
            tunnelEnabled = false,
            wgConfigOriginal = """
                [Interface]
                PrivateKey = iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM=
                Address = 10.44.0.2/32
                [Peer]
                PublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=
                AllowedIPs = 0.0.0.0/0
                Endpoint = vpn.example.net:51820
            """.trimIndent(),
        )
    }

    private class FakeBackend : VpnBackend {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var up: Tunnel? = null
        private var serviceRunning = false

        /** How many more looks at it a stopped service survives. */
        var lingersFor = 0
        private var ending = -1

        /** The service ends after the interface is up, but before the tunnel is entered as such. */
        var endsUnnoticed = 0

        var lookup: suspend () -> Boolean = { true }

        override fun setState(tunnel: Tunnel, state: Tunnel.State, config: Config?) {
            if (state == Tunnel.State.UP) {
                calls += if (ending >= 0) "up while the old service is ending" else "up"
                serviceRunning = endsUnnoticed-- <= 0
                up = tunnel
            } else {
                if (up == null) return
                calls += "down"
                up = null
                if (serviceRunning) ending = lingersFor
            }
            tunnel.onStateChange(state)
        }

        override fun isUp(tunnel: Tunnel) = up === tunnel

        override fun isServiceRunning(): Boolean {
            if (ending >= 0 && ending-- == 0) serviceRunning = false
            return serviceRunning
        }

        /** Another VPN app takes over. */
        fun revoke() {
            val tunnel = up!!
            up = null
            serviceRunning = false
            tunnel.onStateChange(Tunnel.State.DOWN)
        }

        fun alreadyRunning() {
            serviceRunning = true
        }

        override suspend fun awaitMainThread() = Unit
        override suspend fun resolve(endpoint: InetEndpoint) = lookup()
        override fun statistics(tunnel: Tunnel) = emptyList<PeerStatistics>()
    }

    private val backend = FakeBackend()
    private val wireGuard = GoBackendWireGuard("own.package", backend)

    private suspend fun failure(action: suspend () -> Unit): String {
        try {
            action()
        } catch (e: TunnelException) {
            return e.message!!
        }
        throw AssertionError("nothing failed")
    }

    @Test
    fun `the next tunnel waits until the service of the last one is gone`() = runBlocking {
        backend.lingersFor = 30
        wireGuard.up(DIRECT) {}
        wireGuard.down()
        wireGuard.up(DIRECT) {}

        assertEquals(listOf("up", "down", "up"), backend.calls)
    }

    @Test
    fun `an interface that went with the old service is set up once more`() = runBlocking {
        backend.alreadyRunning()
        backend.endsUnnoticed = 1
        var lost = false
        wireGuard.up(DIRECT) { lost = true }

        assertEquals(listOf("up", "down", "up"), backend.calls)
        assertFalse("the repaired loss was reported as well", lost)

        backend.revoke()
        assertTrue("the real one was not", lost)
    }

    @Test
    fun `an interface that keeps going away is a failure and not a connection`() = runBlocking {
        backend.alreadyRunning()
        backend.endsUnnoticed = 2
        val message = failure { wireGuard.up(DIRECT) {} }

        assertTrue(message, "ended the VPN" in message)
        assertEquals(listOf("up", "down", "up", "down"), backend.calls)
    }

    @Test
    fun `a VPN that somebody else took over is not taken back`() = runBlocking {
        backend.endsUnnoticed = 1
        failure { wireGuard.block(DIRECT) {} }

        assertEquals(listOf("up", "down"), backend.calls)
    }

    @Test
    fun `a tunnel can be stopped while the address of its server is being looked up`() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        backend.lookup = {
            asked.complete(Unit)
            awaitCancellation()
        }
        val start = async(Dispatchers.Default) { wireGuard.up(DIRECT) {} }
        withTimeout(5_000) { asked.await() }

        withTimeout(2_000) { start.cancelAndJoin() }
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test
    fun `an address that is not found at once is tried again`() = runBlocking {
        var attempts = 0
        backend.lookup = { ++attempts == 2 }
        wireGuard.up(DIRECT) {}

        assertEquals(2, attempts)
        assertEquals(listOf("up"), backend.calls)
    }
}
