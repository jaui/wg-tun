package com.github.jaui.wgtun.service

import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.github.jaui.wgtun.tunnel.Transport
import com.github.jaui.wgtun.tunnel.TunnelException
import com.github.jaui.wgtun.tunnel.TunnelOrchestrator
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.tunnel.VpnLostException
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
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

        /** Why the next attempt to bring an interface up is turned down. */
        var refusal: BackendException.Reason? = null

        override fun setState(tunnel: Tunnel, state: Tunnel.State, config: Config?) {
            if (state == Tunnel.State.UP) {
                calls += if (ending >= 0) "up while the old service is ending" else "up"
                refusal?.let {
                    refusal = null
                    throw BackendException(it)
                }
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

    // -- blocking traffic after a failure, which must not take the VPN from another app --------

    private object NoTransport : Transport {
        override val isRunning = false
        override suspend fun killOrphans() = 0
        override suspend fun start(
            profile: Profile,
            onProblem: (message: String?) -> Unit,
            onRefused: (message: String) -> Unit,
            onExit: (exitCode: Int, requested: Boolean) -> Unit,
        ) = Unit
        override suspend fun awaitReady(timeoutMs: Long) = true
        override suspend fun stop() = Unit
    }

    /** @return the state and the message a start with the block switched on ends with */
    private suspend fun startWithBlock(): Pair<TunnelState, String> {
        val orchestrator = TunnelOrchestrator(
            transport = NoTransport,
            wireGuard = wireGuard,
            scope = CoroutineScope(Dispatchers.Default),
            log = { },
            blockOnFailure = { true },
        )
        val finished = CompletableDeferred<Unit>()
        orchestrator.onFinished = { finished.complete(Unit) }
        orchestrator.start { DIRECT }
        val state = withTimeout(10_000) {
            orchestrator.state.first { it == TunnelState.BLOCKED || it == TunnelState.FAILED }
        }
        // Only then nothing more is going to happen.
        if (state == TunnelState.FAILED) withTimeout(10_000) { finished.await() }
        return state to orchestrator.lastError.value!!
    }

    @Test
    fun `a VPN lost to another app during the start is not taken back to block with`() = runBlocking {
        backend.endsUnnoticed = 1
        val (state, message) = startWithBlock()

        assertEquals(listOf("up", "down"), backend.calls)
        assertEquals(TunnelState.FAILED, state)
        assertTrue(message, "another VPN app" in message && "NOT blocked" in message)
    }

    @Test
    fun `nor is one that was lost right before the interface came up`() = runBlocking {
        // Android's builder returns nothing then, and only then.
        backend.refusal = BackendException.Reason.TUN_CREATION_ERROR
        val (state, message) = startWithBlock()

        assertEquals(listOf("up"), backend.calls)
        assertEquals(TunnelState.FAILED, state)
        assertTrue(message, "another VPN app" in message && "NOT blocked" in message)
    }

    @Test
    fun `any other failure to start is still answered with the block`() = runBlocking {
        for (reason in BackendException.Reason.entries) {
            if (reason == BackendException.Reason.TUN_CREATION_ERROR) continue
            backend.calls.clear()
            backend.refusal = reason
            val (state, message) = startWithBlock()

            assertEquals("$reason", listOf("up", "up"), backend.calls)
            assertEquals("$reason", TunnelState.BLOCKED, state)
            assertTrue(message, "is blocked until" in message)
            wireGuard.down()
        }
    }

    @Test
    fun `losing the VPN twice in a row is no accident of our own any more`() = runBlocking {
        backend.alreadyRunning()
        backend.endsUnnoticed = 2
        val failure = runCatching { wireGuard.up(DIRECT) {} }.exceptionOrNull()

        assertTrue("$failure", failure is VpnLostException)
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
