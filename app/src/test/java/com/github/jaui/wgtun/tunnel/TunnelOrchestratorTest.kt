package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.Profile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the tunnel's startup order, its state machine and its reconnect loop.
 *
 * These are the failures that show up as "the tunnel sometimes hangs" and that no amount of
 * trying it out will find. They only became testable once the sequencing left [TunnelService]:
 * running on the test scheduler means a 60 second backoff cap is asserted in microseconds
 * rather than waited out.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelOrchestratorTest {

    private companion object {
        val TUNNELLED = Profile(
            id = 1,
            name = "Tunnelled",
            serverUrl = "wss://example.test:443",
            // Throwaway keys: a config has to be a real one to be started.
            wgConfigOriginal = "[Interface]\n" +
                "PrivateKey = iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM=\n" +
                "[Peer]\nPublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=\n" +
                "AllowedIPs = 0.0.0.0/0\nEndpoint = vpn.example.net:51820\n",
        )

        /** No WireGuard config: this app only provides the transport. */
        val TRANSPORT_ONLY = TUNNELLED.copy(name = "Transport only", wgConfigOriginal = "")

        /** Direct: WireGuard straight at its original endpoint, wstunnel never starts. */
        val DIRECT = TUNNELLED.copy(name = "Direct", tunnelEnabled = false)

        /** When the only handshake of a [connected] tunnel took place. */
        const val HANDSHAKE = 1_000L
    }

    /**
     * Records what happened and in which order.
     *
     * The order is the point for half of these tests — "WireGuard came up" is only correct if it
     * happened *after* the listener reported itself.
     */
    private class Recorder {
        val calls = mutableListOf<String>()
        fun record(what: String) = calls.add(what).let { }
    }

    private class FakeTransport(
        private val recorder: Recorder,
        var readyResults: MutableList<Boolean> = mutableListOf(),
        var orphans: Int = 0,
        var startThrows: Exception? = null,
    ) : Transport {
        override var isRunning = false
            private set

        /** One per started process, as the real transport keeps them apart. */
        val exits = mutableListOf<(Int, Boolean) -> Unit>()
        val problems = mutableListOf<(String?) -> Unit>()
        val refusals = mutableListOf<(String) -> Unit>()

        /** Runs while the listener is awaited, i.e. in the middle of a start. */
        var whileAwaiting: suspend () -> Unit = {}

        /** Defaults to ready, so a test only has to say something when it wants a failure. */
        private fun nextReady(): Boolean =
            if (readyResults.isEmpty()) true else readyResults.removeAt(0)

        override suspend fun killOrphans(): Int {
            recorder.record("transport.killOrphans")
            return orphans
        }

        override suspend fun start(
            profile: Profile,
            onProblem: (message: String?) -> Unit,
            onRefused: (message: String) -> Unit,
            onExit: (exitCode: Int, requested: Boolean) -> Unit,
        ) {
            recorder.record("transport.start")
            startThrows?.let { throw it }
            exits += onExit
            problems += onProblem
            refusals += onRefused
            isRunning = true
        }

        override suspend fun awaitReady(timeoutMs: Long): Boolean {
            whileAwaiting()
            val ready = nextReady()
            recorder.record("transport.awaitReady=$ready")
            return ready
        }

        override suspend fun stop() {
            recorder.record("transport.stop")
            isRunning = false
        }

        /** Simulates the process dying on its own, the way the reader thread reports it. */
        fun die(exitCode: Int = 1) {
            isRunning = false
            exits.last()(exitCode, false)
        }
    }

    private class FakeWireGuard(
        private val recorder: Recorder,
        var upThrows: Exception? = null,
        var blockThrows: Exception? = null,
    ) : WireGuard {
        /** Runs while the interface is being established. */
        var whileComingUp: suspend () -> Unit = {}
        var whileBlocking: suspend () -> Unit = {}
        var whileGoingDown: suspend () -> Unit = {}

        /** What Android calls when it takes the interface away. */
        var onDown: () -> Unit = {}
            private set

        var peers = emptyList<PeerStatistics>()

        override suspend fun up(profile: Profile, onDown: () -> Unit) {
            recorder.record("wireGuard.up")
            this.onDown = onDown
            whileComingUp()
            upThrows?.let { throw it }
        }

        override suspend fun block(profile: Profile, onDown: () -> Unit) {
            recorder.record("wireGuard.block")
            this.onDown = onDown
            whileBlocking()
            blockThrows?.let { throw it }
        }

        override suspend fun statistics() = peers

        override suspend fun down() {
            recorder.record("wireGuard.down")
            whileGoingDown()
        }
    }

    private class Fixture(test: TestScope) {
        val recorder = Recorder()
        val transport = FakeTransport(recorder)
        val wireGuard = FakeWireGuard(recorder)
        var finished: Boolean? = null
        var blockOnFailure = false
        var clock = 1_000L

        /**
         * A scope of its own on the test's scheduler, rather than `backgroundScope`.
         *
         * `advanceUntilIdle` does not drive `backgroundScope` — its whole point is that an
         * endless background loop must not make the test spin forever, and the reconnect loop
         * here is exactly such a loop. Sharing only the scheduler keeps virtual time while
         * leaving the work visible to `advanceUntilIdle`. Nothing has to be closed: the
         * scheduler is created fresh per test, so a still-looping job cannot reach the next one.
         */
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))

        val orchestrator = TunnelOrchestrator(
            transport = transport,
            wireGuard = wireGuard,
            scope = scope,
            log = { },
            blockOnFailure = { blockOnFailure },
            now = { clock },
        ).apply { onFinished = { failed -> finished = failed } }

        val calls: List<String> get() = recorder.calls
    }

    // -- what the notification is built from ---------------------------------------------

    @Test
    fun `the running profile's transport mode is published`() {
        // The notification said "running through wstunnel" for every connection, including
        // profiles that bypass it. It had no way to know; now it does.
        runTest {
            val f = Fixture(this)

            f.orchestrator.start { DIRECT }
            advanceUntilIdle()

            assertEquals(false, f.orchestrator.activeProfileTunnelled.value)
            assertEquals("Direct", f.orchestrator.activeProfileName.value)
        }

        runTest {
            val f = Fixture(this)

            f.orchestrator.start { TUNNELLED }
            advanceUntilIdle()

            assertEquals(true, f.orchestrator.activeProfileTunnelled.value)
        }
    }

    // -- startup order ------------------------------------------------------------------

    @Test
    fun `WireGuard is only brought up after the transport reports its listener`() = runTest {
        val f = Fixture(this)

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(
            listOf(
                "transport.killOrphans",
                "transport.start",
                "transport.awaitReady=true",
                "wireGuard.up",
            ),
            f.calls,
        )
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
    }

    @Test
    fun `the state is STARTING before start returns, so the service can go foreground`() = runTest {
        val f = Fixture(this)

        f.orchestrator.start { TUNNELLED }

        // No advanceUntilIdle: this asserts what is true synchronously.
        assertEquals(TunnelState.STARTING, f.orchestrator.state.value)
    }

    @Test
    fun `a transport-only profile stops at WS_UP without touching WireGuard`() = runTest {
        val f = Fixture(this)

        f.orchestrator.start { TRANSPORT_ONLY }
        advanceUntilIdle()

        assertEquals(TunnelState.WS_UP, f.orchestrator.state.value)
        assertTrue("WireGuard was touched: ${f.calls}", f.calls.none { it.startsWith("wireGuard") })
    }

    @Test
    fun `a direct profile never starts wstunnel`() = runTest {
        val f = Fixture(this)

        f.orchestrator.start { DIRECT }
        advanceUntilIdle()

        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
        assertEquals(listOf("wireGuard.up"), f.calls)
    }

    @Test
    fun `a second start while running is ignored`() = runTest {
        val f = Fixture(this)

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(1, f.calls.count { it == "transport.start" })
    }

    // -- teardown -----------------------------------------------------------------------

    @Test
    fun `stopping takes WireGuard down before the transport underneath it`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.recorder.calls.clear()

        f.orchestrator.stop()
        advanceUntilIdle()

        assertEquals(listOf("wireGuard.down", "transport.stop"), f.calls)
        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
        assertEquals(false, f.finished)
    }

    @Test
    fun `a failure tears down in the same order and reports itself as a failure`() = runTest {
        val f = Fixture(this)
        f.wireGuard.upThrows = TunnelException("The TUN interface could not be created.")

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertEquals("The TUN interface could not be created.", f.orchestrator.lastError.value)
        // WireGuard never came up, so only the transport has to come down.
        assertEquals("transport.stop", f.calls.last())
        assertEquals(true, f.finished)
    }

    @Test
    fun `an unstartable transport fails with the reason rather than hanging`() = runTest {
        val f = Fixture(this)
        f.transport.startThrows = IllegalStateException("libwstunnel.so not found")

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertEquals("libwstunnel.so not found", f.orchestrator.lastError.value)
    }

    @Test
    fun `a listener that never reports fails instead of bringing WireGuard up blind`() = runTest {
        val f = Fixture(this)
        f.transport.readyResults = mutableListOf(false)

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(
            "unexpected reason: ${f.orchestrator.lastError.value}",
            f.orchestrator.lastError.value!!.contains("did not report a UDP listener"),
        )
        assertTrue("WireGuard was brought up anyway", f.calls.none { it == "wireGuard.up" })
    }

    @Test
    fun `a missing profile fails without starting anything`() = runTest {
        val f = Fixture(this)

        f.orchestrator.start { null }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertEquals("No profile configured.", f.orchestrator.lastError.value)
        assertTrue(f.calls.none { it == "transport.start" })
    }

    @Test
    fun `an invalid profile is refused with the validation reason`() = runTest {
        val f = Fixture(this)

        f.orchestrator.start { TUNNELLED.copy(serverUrl = "http://nope") }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(
            "unexpected reason: ${f.orchestrator.lastError.value}",
            f.orchestrator.lastError.value!!.contains("must start with wss:// or ws://"),
        )
    }

    // -- reconnect loop -----------------------------------------------------------------

    @Test
    fun `a dying transport goes DEGRADED and leaves WireGuard up`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.recorder.calls.clear()

        f.transport.die()

        assertEquals(TunnelState.DEGRADED, f.orchestrator.state.value)
        // The endpoint is loopback, so the interface picks straight back up once the transport
        // returns. Tearing it down would drop every connection over a momentary outage.
        assertTrue("WireGuard was taken down: ${f.calls}", f.calls.none { it == "wireGuard.down" })
    }

    @Test
    fun `the retry delay doubles from 2s and is capped at 60s`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        // Every reconnect attempt fails, so the loop keeps backing off.
        f.transport.readyResults = MutableList(20) { false }
        f.transport.die()

        // Retries beyond the one that started the tunnel.
        fun retries() = f.calls.count { it == "transport.start" } - 1

        val expected = listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L)
        var dueAt = 0L
        for ((attempt, wait) in expected.withIndex()) {
            // Absolute rather than relative: each round needs one tick *past* its deadline to
            // let the task run, and adding those ticks up would drift the next deadline early.
            dueAt += wait
            advanceTimeBy(dueAt - currentTime)
            assertEquals("retry ${attempt + 1} fired before its ${wait}ms were up", attempt, retries())

            advanceTimeBy(1)
            assertEquals("retry ${attempt + 1} did not fire after ${wait}ms", attempt + 1, retries())
        }
        assertEquals(TunnelState.DEGRADED, f.orchestrator.state.value)
    }

    @Test
    fun `a successful reconnect restores the state and resets the backoff`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        // Fail once, then come back.
        f.transport.readyResults = mutableListOf(false, true)
        f.transport.die()
        advanceUntilIdle()

        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)

        // The reset is only observable on the next outage: if the backoff had kept growing, the
        // first retry would now be 8s rather than 2s away.
        f.recorder.calls.clear()
        f.transport.readyResults = mutableListOf(true)
        f.transport.die()
        advanceTimeBy(2_001)

        assertTrue("no retry 2s after the second outage", f.calls.contains("transport.start"))
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
    }

    @Test
    fun `a transport-only tunnel comes back as WS_UP, not WG_UP`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TRANSPORT_ONLY }
        advanceUntilIdle()

        f.transport.die()
        advanceUntilIdle()

        assertEquals(TunnelState.WS_UP, f.orchestrator.state.value)
    }

    @Test
    fun `stopping while DEGRADED breaks the reconnect loop`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.transport.readyResults = MutableList(20) { false }
        f.transport.die()
        assertEquals(TunnelState.DEGRADED, f.orchestrator.state.value)

        f.orchestrator.stop()
        advanceUntilIdle()
        f.recorder.calls.clear()

        // Well past several backoff windows: nothing may try to reconnect any more.
        advanceTimeBy(300_000)
        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
        assertEquals(emptyList<String>(), f.calls)
    }

    @Test
    fun `a transport that dies after a stop does not resurrect the tunnel`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.orchestrator.stop()
        advanceUntilIdle()

        f.transport.die()
        advanceUntilIdle()

        // The run this process belonged to is over. Its end is neither an outage to ride out nor
        // a failure to report: the user switched the tunnel off and it is off.
        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
        assertTrue(f.calls.none { it == "transport.start" && f.calls.indexOf(it) > 2 })
    }

    @Test
    fun `a requested exit is not treated as an outage`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        f.transport.exits.last()(0, true)
        advanceUntilIdle()

        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
    }

    @Test
    fun `shutdown brings everything down without waiting for a state change`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.recorder.calls.clear()

        f.orchestrator.shutdown()

        assertEquals(listOf("wireGuard.down", "transport.stop"), f.calls)
        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
    }

    // -- events that arrive in the middle of something ------------------------------------

    @Test
    fun `a transport that dies while WireGuard is coming up is restarted, not reported as up`() =
        runTest {
            val f = Fixture(this)
            f.wireGuard.whileComingUp = { f.transport.die() }

            f.orchestrator.start { TUNNELLED }
            // Short of the first retry: the outage has to be visible while it lasts.
            advanceTimeBy(1_000)
            assertEquals(TunnelState.DEGRADED, f.orchestrator.state.value)

            advanceUntilIdle()
            assertEquals(2, f.calls.count { it == "transport.start" })
            assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
        }

    @Test
    fun `a transport that dies right after its announcement fails the start`() = runTest {
        // wstunnel announces its listener before it binds the socket. With the port taken, the
        // announcement appears all the same and the process is gone a moment later.
        val f = Fixture(this)
        f.transport.whileAwaiting = { f.transport.die() }

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue("WireGuard was brought up anyway", f.calls.none { it == "wireGuard.up" })
    }

    @Test
    fun `stopping while WireGuard is coming up ends in IDLE with everything down`() = runTest {
        val f = Fixture(this)
        f.wireGuard.whileComingUp = { withContext(NonCancellable) { delay(1_000) } }
        f.orchestrator.start { TUNNELLED }
        advanceTimeBy(500)

        f.orchestrator.stop()
        advanceUntilIdle()

        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
        assertEquals(listOf("wireGuard.down", "transport.stop"), f.calls.takeLast(2))
    }

    @Test
    fun `stopping while the transport is starting never brings WireGuard up`() = runTest {
        val f = Fixture(this)
        f.transport.whileAwaiting = { delay(1_000) }
        f.orchestrator.start { TUNNELLED }
        advanceTimeBy(500)

        f.orchestrator.stop()
        advanceUntilIdle()

        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
        assertTrue("WireGuard was brought up", f.calls.none { it == "wireGuard.up" })
        assertEquals("transport.stop", f.calls.last())
    }

    @Test
    fun `a start right after a stop waits until the old tunnel is gone`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.recorder.calls.clear()

        f.orchestrator.stop()
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(
            listOf(
                "wireGuard.down",
                "transport.stop",
                "transport.killOrphans",
                "transport.start",
                "transport.awaitReady=true",
                "wireGuard.up",
            ),
            f.calls,
        )
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
        // The service would otherwise take this for the end and stop itself.
        assertNull("the stop reported itself over the new tunnel", f.finished)
    }

    @Test
    fun `the exit of an earlier process does not disturb the current one`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.transport.die()
        advanceUntilIdle()
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)

        f.transport.exits.first()(1, false)
        advanceUntilIdle()

        assertEquals(2, f.calls.count { it == "transport.start" })
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
    }

    // -- which profile is running -----------------------------------------------------------

    @Test
    fun `starting another profile replaces the running one`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start(profileId = 1) { TUNNELLED }
        advanceUntilIdle()
        assertEquals(1L, f.orchestrator.runningProfileId.value)
        f.recorder.calls.clear()

        f.orchestrator.start(profileId = 2) { DIRECT.copy(id = 2) }
        advanceUntilIdle()

        assertEquals(listOf("wireGuard.down", "transport.stop", "wireGuard.up"), f.calls)
        assertEquals(2L, f.orchestrator.runningProfileId.value)
        assertEquals("Direct", f.orchestrator.activeProfileName.value)
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
    }

    @Test
    fun `the running profile is only restarted when that is asked for`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start(profileId = 1) { TUNNELLED }
        advanceUntilIdle()

        f.orchestrator.start(profileId = 1) { TUNNELLED }
        advanceUntilIdle()
        assertEquals(1, f.calls.count { it == "wireGuard.up" })

        f.orchestrator.start(profileId = 1, replace = true) { TUNNELLED }
        advanceUntilIdle()
        assertEquals(2, f.calls.count { it == "wireGuard.up" })
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
    }

    @Test
    fun `the running profile outlives a failure but not a stop`() = runTest {
        val f = Fixture(this)
        f.wireGuard.upThrows = TunnelException("no")
        f.orchestrator.start(profileId = 1) { TUNNELLED }
        advanceUntilIdle()
        assertEquals("the reason has nobody to belong to", 1L, f.orchestrator.runningProfileId.value)

        f.orchestrator.stop()
        advanceUntilIdle()
        assertNull(f.orchestrator.runningProfileId.value)
    }

    // -- losing the interface ----------------------------------------------------------------

    @Test
    fun `losing the VPN before it is up is not answered with a block either`() = runTest {
        val f = Fixture(this)
        f.blockOnFailure = true
        f.wireGuard.upThrows = VpnLostException("another VPN app took over.")

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertTrue("${f.calls}", "wireGuard.block" !in f.calls)
        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.orchestrator.lastError.value!!.contains("NOT blocked"))
        assertEquals(true, f.finished)
    }

    @Test
    fun `losing the VPN to another app is a failure and takes the transport down`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        f.wireGuard.onDown()
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.orchestrator.lastError.value!!.contains("another VPN app"))
        assertEquals("transport.stop", f.calls.last())
        assertEquals(true, f.finished)
    }

    @Test
    fun `an interface going down because it was told to is no failure`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        val onDown = f.wireGuard.onDown

        f.orchestrator.stop()
        onDown()
        advanceUntilIdle()

        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)
    }

    // -- trouble that does not end the process -----------------------------------------------

    @Test
    fun `a transport problem is shown until WireGuard gets a handshake through`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        f.clock = 5_000
        f.transport.problems.last()("certificate trouble")
        assertEquals("certificate trouble", f.orchestrator.lastError.value)
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)

        // From before the trouble started, so it proves nothing.
        f.wireGuard.peers = listOf(peer(handshakeAt = 4_000))
        f.orchestrator.currentStatistics()
        assertEquals("certificate trouble", f.orchestrator.lastError.value)

        f.wireGuard.peers = listOf(peer(handshakeAt = 6_000))
        f.orchestrator.currentStatistics()
        assertNull(f.orchestrator.lastError.value)
    }

    // -- blocking after a failure ------------------------------------------------------------

    @Test
    fun `a failed tunnel releases its traffic unless told otherwise`() = runTest {
        val f = Fixture(this)
        f.transport.readyResults = mutableListOf(false)

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertTrue(f.calls.none { it == "wireGuard.block" })
        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue("blocked" !in f.orchestrator.lastError.value!!)
    }

    @Test
    fun `with the block switched on a failed tunnel holds its traffic back until stopped`() =
        runTest {
            val f = Fixture(this)
            f.blockOnFailure = true
            f.transport.readyResults = mutableListOf(false)

            f.orchestrator.start { TUNNELLED }
            advanceUntilIdle()

            assertEquals(TunnelState.BLOCKED, f.orchestrator.state.value)
            assertTrue(f.orchestrator.lastError.value!!.contains("blocked until you switch"))
            assertEquals(listOf("transport.stop", "wireGuard.block"), f.calls.takeLast(2))
            // The service carries the interface, so it must not be told that this is over.
            assertNull(f.finished)

            f.orchestrator.stop()
            advanceUntilIdle()
            assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
            assertTrue(f.calls.contains("wireGuard.down"))
            assertEquals(false, f.finished)
        }

    @Test
    fun `a block that cannot be established says that nothing is blocked`() = runTest {
        val f = Fixture(this)
        f.blockOnFailure = true
        f.transport.readyResults = mutableListOf(false)
        f.wireGuard.blockThrows = TunnelException("no permission")

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.orchestrator.lastError.value!!.contains("NOT blocked"))
        assertEquals(true, f.finished)
    }

    @Test
    fun `losing the VPN is never answered with a block, and says so`() = runTest {
        val f = Fixture(this)
        f.blockOnFailure = true
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        f.wireGuard.onDown()
        advanceUntilIdle()

        assertTrue(f.calls.none { it == "wireGuard.block" })
        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.orchestrator.lastError.value!!.contains("NOT blocked"))
    }

    @Test
    fun `losing the block itself is reported`() = runTest {
        val f = Fixture(this)
        f.blockOnFailure = true
        f.transport.readyResults = mutableListOf(false)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        assertEquals(TunnelState.BLOCKED, f.orchestrator.state.value)

        f.wireGuard.onDown()
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.orchestrator.lastError.value!!.contains("NOT blocked"))
        assertEquals(true, f.finished)
    }

    @Test
    fun `a transport-only profile has nothing to block`() = runTest {
        val f = Fixture(this)
        f.blockOnFailure = true
        f.transport.readyResults = mutableListOf(false)

        f.orchestrator.start { TRANSPORT_ONLY }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.calls.none { it == "wireGuard.block" })
        assertTrue("blocked" !in f.orchestrator.lastError.value!!)
    }

    private fun peer(handshakeAt: Long, rx: Long = 0, tx: Long = 0, key: String = "y") = PeerStatistics(
        publicKey = key,
        rxBytes = rx,
        txBytes = tx,
        latestHandshakeEpochMillis = handshakeAt,
    )

    @Test
    fun `a block that is lost while it is being set up is not announced`() = runTest {
        val f = Fixture(this)
        f.blockOnFailure = true
        f.wireGuard.upThrows = TunnelException("no route.")
        // Another VPN app takes over in the very moment the block comes up.
        f.wireGuard.whileBlocking = { f.wireGuard.onDown() }

        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.orchestrator.lastError.value!!.contains("NOT blocked"))
        assertEquals(true, f.finished)
        assertEquals("transport.stop", f.calls.last())
    }

    // -- configs that must not be started ------------------------------------------------------

    @Test
    fun `a config nothing would go through is refused before anything is started`() = runTest {
        val f = Fixture(this)
        f.blockOnFailure = true
        val noRoute = TUNNELLED.wgConfigOriginal.replace("AllowedIPs = 0.0.0.0/0\n", "")

        f.orchestrator.start { TUNNELLED.copy(wgConfigOriginal = noRoute) }
        advanceUntilIdle()

        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.orchestrator.lastError.value!!.contains("no allowed IPs"))
        assertTrue("${f.calls}", "transport.start" !in f.calls && "wireGuard.up" !in f.calls)
    }

    // -- whether anybody answers ----------------------------------------------------------------

    /** One poll of the counters, as the service does it every two seconds. */
    private suspend fun Fixture.poll(vararg peers: PeerStatistics) {
        clock += TunnelOrchestrator.STATISTICS_INTERVAL_MS
        wireGuard.peers = peers.toList()
        orchestrator.currentStatistics()
    }

    @Test
    fun `a tunnel only counts as connected once the server has answered`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)

        f.poll(peer(handshakeAt = 0, tx = 148))
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)

        f.poll(peer(handshakeAt = f.clock, rx = 92, tx = 148))
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)
    }

    @Test
    fun `calls that nobody answers are reported, and the tunnel stays up`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { DIRECT }
        advanceUntilIdle()

        repeat(20) { f.poll(peer(handshakeAt = 0, tx = 148L * it)) }

        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
        assertEquals(TunnelOrchestrator.NO_ANSWER, f.orchestrator.lastError.value)
        assertTrue("the traffic would leave the tunnel", "wireGuard.down" !in f.calls)

        f.poll(peer(handshakeAt = f.clock, rx = 92, tx = 5_000))
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)
    }

    @Test
    fun `a peer without keepalive and without traffic is not taken for an outage`() = runTest {
        // WireGuard has nothing to send, so it does not even try.
        val f = Fixture(this)
        f.orchestrator.start { DIRECT }
        advanceUntilIdle()

        repeat(500) { f.poll(peer(handshakeAt = 0)) }
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)

        // The same after a session has run out: hours later nothing is wrong.
        val last = f.clock
        f.poll(peer(handshakeAt = last, rx = 92, tx = 148))
        repeat(500) { f.poll(peer(handshakeAt = last, rx = 92, tx = 148)) }
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)
    }

    @Test
    fun `a connection that stops answering is no longer called connected`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        val last = f.clock + 1
        f.poll(peer(handshakeAt = last, rx = 92, tx = 148))
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)

        // Not only once the session has run out after three minutes, as it used to be: within ten
        // seconds of receiving data a peer sends at least an empty packet back. Half a minute
        // leaves room for that one to get lost, and for the handshakes WireGuard then asks for.
        var tx = 148L
        repeat(14) {
            tx += 1_452
            f.poll(peer(handshakeAt = last, rx = 92, tx = tx))
        }
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        f.poll(peer(handshakeAt = last, rx = 92, tx = tx + 1_452))

        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
        assertEquals(TunnelOrchestrator.NO_ANSWER, f.orchestrator.lastError.value)
        assertTrue("the traffic would leave the tunnel", "wireGuard.down" !in f.calls)
    }

    /** Polls for [seconds] and returns every state that was seen, without repetitions. */
    private suspend fun Fixture.statesDuring(
        seconds: Int,
        peers: (second: Int) -> List<PeerStatistics>,
    ): List<TunnelState> {
        val seen = mutableListOf(orchestrator.state.value)
        for (second in 2..seconds step 2) {
            poll(*peers(second).toTypedArray())
            if (seen.last() != orchestrator.state.value) seen += orchestrator.state.value
        }
        return seen
    }

    private suspend fun TestScope.connected(profile: Profile = TUNNELLED): Fixture {
        val f = Fixture(this)
        f.orchestrator.start { profile }
        advanceUntilIdle()
        f.poll(peer(handshakeAt = 0))
        f.poll(peer(HANDSHAKE, rx = 92, tx = 148))
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        return f
    }

    @Test
    fun `keepalives that need no answer are no reason for doubt`() = runTest {
        // An idle connection: 32 bytes every so often, and for two minutes nothing comes back.
        for (interval in listOf(1, 5, 25)) {
            val f = connected()
            val states = f.statesDuring(120) { second ->
                listOf(peer(HANDSHAKE, rx = 92, tx = 148L + second / interval * 32))
            }
            assertEquals("every $interval s", listOf(TunnelState.CONNECTED), states)
        }
    }

    @Test
    fun `sending without a word from the other side is fine as long as it is acknowledged`() = runTest {
        // What a peer that has no data to send back does: an empty packet every ten seconds.
        val f = connected()
        f.orchestrator.onNetworkChanged(available = true)
        val states = f.statesDuring(120) { second ->
            listOf(peer(HANDSHAKE, rx = 92L + (second - 1) / 10 * 32, tx = 148L + second * 1_452))
        }
        assertEquals(listOf(TunnelState.CONNECTED), states)
    }

    @Test
    fun `a clock that is set back does not keep a dead connection alive`() = runTest {
        val f = Fixture(this)
        f.clock = 10_000_000
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        val handshake = f.clock + 1
        f.poll(peer(handshake, rx = 92, tx = 148))

        f.clock -= 3_600_000
        val states = f.statesDuring(30) { listOf(peer(handshake, rx = 92, tx = 148L + it * 1_452)) }
        assertEquals(listOf(TunnelState.CONNECTED, TunnelState.WG_UP), states)
    }

    // -- several peers ----------------------------------------------------------------------------

    @Test
    fun `a peer that answers does not hide one that does not`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { DIRECT }
        advanceUntilIdle()
        f.poll(peer(0, key = "alive+peer"), peer(0, key = "dead+peer"))

        val states = f.statesDuring(600) { second ->
            listOf(
                peer(f.clock, rx = second * 32L, tx = second * 32L, key = "alive+peer"),
                peer(0, tx = second * 148L, key = "dead+peer"),
            )
        }
        assertEquals(listOf(TunnelState.WG_UP, TunnelState.CONNECTED, TunnelState.WG_UP), states)
        val message = f.orchestrator.lastError.value!!
        assertTrue(message, "dead+pee" in message && "alive" !in message)

        f.poll(
            peer(f.clock, rx = 99_999, key = "alive+peer"),
            peer(f.clock, rx = 92, tx = 99_999, key = "dead+peer"),
        )
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)
    }

    @Test
    fun `a peer nothing is sent to is not broken`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { DIRECT }
        advanceUntilIdle()
        val answering = { second: Int -> peer(f.clock, rx = second * 32L, tx = second * 80L, key = "a") }

        f.statesDuring(600) { listOf(answering(it), peer(0, key = "b")) }
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)

        // Somebody tried to reach it once, and WireGuard went on for another 90 seconds.
        f.statesDuring(100) { listOf(answering(600 + it), peer(0, tx = it / 5 * 148L, key = "b")) }
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
        f.statesDuring(320) { listOf(answering(700 + it), peer(0, tx = 20 * 148L, key = "b")) }
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)
    }

    // -- another network ----------------------------------------------------------------------------

    @Test
    fun `a change of network that WireGuard survives does not show`() = runTest {
        val f = connected()
        var rx = 92L
        val states = f.statesDuring(60) { second ->
            if (second == 10) f.orchestrator.onNetworkChanged(available = false)
            if (second == 14) f.orchestrator.onNetworkChanged(available = true)
            // Nothing arrives for a few seconds, until the server knows the new address.
            if (second !in 10..18) rx += 1_452
            listOf(peer(HANDSHAKE, rx = rx, tx = 148L + second * 1_452))
        }
        assertEquals(listOf(TunnelState.CONNECTED), states)

        // Nor does one while nothing is being sent.
        f.orchestrator.onNetworkChanged(available = true)
        val idle = f.statesDuring(600) { listOf(peer(HANDSHAKE, rx = rx, tx = 90_000)) }
        assertEquals(listOf(TunnelState.CONNECTED), idle)
    }

    @Test
    fun `after a change of network it takes less silence to say so`() = runTest {
        val f = connected()
        f.orchestrator.onNetworkChanged(available = true)

        val states = f.statesDuring(14) { listOf(peer(HANDSHAKE, rx = 92, tx = 148L + it * 1_452)) }
        assertEquals(listOf(TunnelState.CONNECTED, TunnelState.WG_UP), states)
        // Too early for more than "waiting": the server may well be fine.
        assertNull(f.orchestrator.lastError.value)

        f.statesDuring(16) { listOf(peer(HANDSHAKE, rx = 92, tx = 50_000L + it * 1_452)) }
        assertEquals(TunnelOrchestrator.NO_ANSWER, f.orchestrator.lastError.value)
    }

    @Test
    fun `without any network nothing is called connected, even if nothing can be sent`() = runTest {
        val f = connected(DIRECT)
        f.orchestrator.onNetworkChanged(available = false)
        val same = { _: Int -> listOf(peer(HANDSHAKE, rx = 92, tx = 148)) }

        assertEquals(listOf(TunnelState.CONNECTED), f.statesDuring(8, same))
        assertEquals(listOf(TunnelState.CONNECTED, TunnelState.WG_UP), f.statesDuring(2, same))

        f.orchestrator.onNetworkChanged(available = true)
        f.statesDuring(4, same)
        f.poll(peer(HANDSHAKE, rx = 1_544, tx = 1_600))
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
    }

    @Test
    fun `a change of network starts and stops nothing`() = runTest {
        val f = connected()
        val before = f.calls.toList()

        f.orchestrator.onNetworkChanged(available = false)
        f.statesDuring(120) { listOf(peer(HANDSHAKE, rx = 92, tx = 148L + it * 1_452)) }
        f.orchestrator.onNetworkChanged(available = true)
        advanceUntilIdle()

        assertEquals(before, f.calls)
    }

    @Test
    fun `after an outage of the transport the old handshake proves nothing`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        val before = f.clock + 1
        f.poll(peer(handshakeAt = before, rx = 92))
        f.transport.die()
        assertEquals(TunnelState.DEGRADED, f.orchestrator.state.value)
        f.poll(peer(handshakeAt = before, rx = 92))
        advanceUntilIdle()

        repeat(3) { f.poll(peer(handshakeAt = before, rx = 92)) }
        assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)

        // Not only a handshake counts: whatever is received has been authenticated.
        f.poll(peer(handshakeAt = before, rx = 124))
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
    }

    // -- a server that says no --------------------------------------------------------------------

    @Test
    fun `a transport that is refused is stopped and comes back with growing pauses`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        f.recorder.calls.clear()

        val pauses = mutableListOf<Long>()
        repeat(7) {
            val since = currentTime
            f.transport.refusals.last()("refused")
            assertEquals(TunnelState.DEGRADED, f.orchestrator.state.value)
            assertEquals("refused", f.orchestrator.lastError.value)
            advanceUntilIdle()
            pauses += currentTime - since
            f.clock += pauses.last()
            // Back, but the server has not changed its mind, and nobody claims it has.
            assertEquals(TunnelState.WG_UP, f.orchestrator.state.value)
            assertEquals("refused", f.orchestrator.lastError.value)
        }

        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), pauses)
        assertEquals("transport.stop", f.calls.first())
        assertTrue("the traffic would leave the tunnel", "wireGuard.down" !in f.calls)

        // An answer ends it, and the next outage starts over.
        f.poll(peer(handshakeAt = f.clock + 1, rx = 92))
        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        assertNull(f.orchestrator.lastError.value)
        val since = currentTime
        f.transport.refusals.last()("refused")
        advanceUntilIdle()
        assertEquals(2_000L, currentTime - since)
    }

    @Test
    fun `a refusal reported by a process that is already replaced is ignored`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        val old = f.transport.refusals.last()
        old("refused")
        old("refused")
        advanceUntilIdle()
        f.poll(peer(handshakeAt = f.clock + 1))
        old("refused")

        assertEquals(TunnelState.CONNECTED, f.orchestrator.state.value)
        assertEquals(2, f.calls.count { it == "transport.start" })
    }

    // -- trouble a transport-only profile cannot disprove ---------------------------------------

    @Test
    fun `a problem that is not reported again is over, without a handshake to prove it`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TRANSPORT_ONLY }
        advanceUntilIdle()
        val report = f.transport.problems.last()
        report("certificate trouble")

        // wstunnel pauses for up to 30 s between two attempts here, so that alone means nothing.
        f.clock += 40_000
        f.orchestrator.currentStatistics()
        assertEquals("certificate trouble", f.orchestrator.lastError.value)
        report("certificate trouble")
        f.clock += 40_000
        f.orchestrator.currentStatistics()
        assertEquals("certificate trouble", f.orchestrator.lastError.value)

        f.clock += 20_000
        f.orchestrator.currentStatistics()
        assertNull(f.orchestrator.lastError.value)
        assertEquals(TunnelState.WS_UP, f.orchestrator.state.value)
    }

    @Test
    fun `a problem that is reported to be over is gone at once`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TRANSPORT_ONLY }
        advanceUntilIdle()

        f.transport.problems.last()("certificate trouble")
        f.transport.problems.last()(null)
        assertNull(f.orchestrator.lastError.value)
    }

    // -- stopping in the middle of a failure ------------------------------------------------------

    @Test
    fun `a stop while the block is being set up ends as stopped, and is reported once`() = runTest {
        val f = Fixture(this)
        val finished = mutableListOf<Boolean>()
        f.orchestrator.onFinished = { finished += it }
        f.blockOnFailure = true
        f.wireGuard.upThrows = TunnelException("no route.")
        f.wireGuard.whileBlocking = { delay(500) }
        f.orchestrator.start { TUNNELLED }
        advanceTimeBy(100)
        assertEquals("wireGuard.block", f.calls.last())

        f.orchestrator.stop()
        advanceUntilIdle()

        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
        assertEquals(listOf(false), finished)
        assertTrue("wireGuard.down" in f.calls)
    }

    @Test
    fun `nobody reads connected while the service is being shut down`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()
        val seen = mutableListOf<TunnelState>()
        f.wireGuard.whileGoingDown = { seen += f.orchestrator.state.value }

        f.orchestrator.shutdown()

        assertEquals(listOf(TunnelState.STOPPING), seen)
        assertEquals(TunnelState.IDLE, f.orchestrator.state.value)
    }
}
