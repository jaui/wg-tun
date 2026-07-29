package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.Profile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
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
            wgConfigOriginal = "[Interface]\nPrivateKey = x\n[Peer]\nPublicKey = y\n",
        )

        /** No WireGuard config: this app only provides the transport. */
        val TRANSPORT_ONLY = TUNNELLED.copy(name = "Transport only", wgConfigOriginal = "")

        /** Direct: WireGuard straight at its original endpoint, wstunnel never starts. */
        val DIRECT = TUNNELLED.copy(name = "Direct", tunnelEnabled = false)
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

        var onExit: ((Int, Boolean) -> Unit)? = null
            private set

        /** Defaults to ready, so a test only has to say something when it wants a failure. */
        private fun nextReady(): Boolean =
            if (readyResults.isEmpty()) true else readyResults.removeAt(0)

        override suspend fun killOrphans(): Int {
            recorder.record("transport.killOrphans")
            return orphans
        }

        override suspend fun start(
            profile: Profile,
            onExit: (exitCode: Int, requested: Boolean) -> Unit,
        ) {
            recorder.record("transport.start")
            startThrows?.let { throw it }
            this.onExit = onExit
            isRunning = true
        }

        override suspend fun awaitReady(timeoutMs: Long): Boolean {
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
            onExit?.invoke(exitCode, false)
        }
    }

    private class FakeWireGuard(
        private val recorder: Recorder,
        var upThrows: Exception? = null,
    ) : WireGuard {
        override suspend fun up(profile: Profile) {
            recorder.record("wireGuard.up")
            upThrows?.let { throw it }
        }

        override suspend fun down() {
            recorder.record("wireGuard.down")
        }
    }

    private class Fixture(test: TestScope) {
        val recorder = Recorder()
        val transport = FakeTransport(recorder)
        val wireGuard = FakeWireGuard(recorder)
        var finished: Boolean? = null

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

        // IDLE is not active, so this is a failure to report, not an outage to ride out.
        assertEquals(TunnelState.FAILED, f.orchestrator.state.value)
        assertTrue(f.calls.none { it == "transport.start" && f.calls.indexOf(it) > 2 })
    }

    @Test
    fun `a requested exit is not treated as an outage`() = runTest {
        val f = Fixture(this)
        f.orchestrator.start { TUNNELLED }
        advanceUntilIdle()

        f.orchestrator.onTransportExited(exitCode = 0, requested = true)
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
}
