package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.Profile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The wstunnel side of a tunnel, as the orchestrator needs it.
 *
 * Every method is `suspend` because every one of them blocks for seconds in the real
 * implementation — killing orphans walks `/proc`, and stopping waits out a SIGTERM grace period.
 * Saying so in the signature beats a comment asking callers to stay off the main thread.
 */
interface Transport {
    val isRunning: Boolean

    /** @return the number of leftover processes killed */
    suspend fun killOrphans(): Int

    /** @throws Exception if the process could not be started at all */
    suspend fun start(profile: Profile, onExit: (exitCode: Int, requested: Boolean) -> Unit)

    /** @return true if the listener reported itself within [timeoutMs] */
    suspend fun awaitReady(timeoutMs: Long): Boolean

    suspend fun stop()
}

/**
 * The WireGuard side.
 *
 * [up] is expected to throw [TunnelException] with a message fit to put in front of the user —
 * translating `BackendException.Reason` into English is the implementation's job, not the
 * orchestrator's.
 */
interface WireGuard {
    suspend fun up(profile: Profile)
    suspend fun down()

    /**
     * Per-peer counters and handshake times, or empty when nothing is up.
     *
     * Must not throw: this is polled on a timer, and a tunnel going down mid-poll is the normal
     * case rather than an error worth propagating into the state machine.
     */
    suspend fun statistics(): List<PeerStatistics> = emptyList()
}

/** A failure whose message is meant for the user rather than for a log. */
class TunnelException(message: String) : Exception(message)

/**
 * Owns the tunnel's startup order, its state machine and its reconnect loop.
 *
 * Deliberately free of Android types: this is the part whose bugs show up as "the tunnel
 * sometimes hangs", and it can only be tested if it does not need a device. [TunnelService]
 * keeps what genuinely belongs to Android — intents, the foreground notification, the
 * `GoBackend` instance — and hands the rest in through [Transport] and [WireGuard].
 *
 * Everything runs on the injected [scope], so a test can drive the backoff with virtual time
 * instead of waiting out a real minute.
 */
class TunnelOrchestrator(
    private val transport: Transport,
    private val wireGuard: WireGuard,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = LogBuffer::appendInternal,
    private val readyTimeoutMs: Long = READY_TIMEOUT_MS,
    private val backoffStartMs: Long = BACKOFF_START_MS,
    private val backoffMaxMs: Long = BACKOFF_MAX_MS,
) {

    companion object {
        const val READY_TIMEOUT_MS = 20_000L

        /** Process-level restart backoff, doubling from the first up to the cap. */
        const val BACKOFF_START_MS = 2_000L
        const val BACKOFF_MAX_MS = 60_000L

        /**
         * How often the peer counters are refreshed while the tunnel is up.
         *
         * Two seconds is a compromise: WireGuard rekeys about every two minutes, so a slower poll
         * would show a handshake age that is mostly wrong, and a faster one buys nothing a human
         * can read. The call itself is a UAPI read over a local socket, which costs far less than
         * the tunnel it is measuring.
         */
        const val STATISTICS_INTERVAL_MS = 2_000L
    }

    private val _state = MutableStateFlow(TunnelState.IDLE)
    val state: StateFlow<TunnelState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _activeProfileName = MutableStateFlow<String?>(null)
    val activeProfileName: StateFlow<String?> = _activeProfileName.asStateFlow()

    private val _activeProfileTunnelled = MutableStateFlow(true)

    /**
     * Whether the running profile goes through wstunnel.
     *
     * Needed by whoever describes the connection to the user: "running through wstunnel" is a
     * lie for a direct profile, and the notification had no way to know.
     */
    val activeProfileTunnelled: StateFlow<Boolean> = _activeProfileTunnelled.asStateFlow()

    /**
     * Per-peer counters right now, or empty when WireGuard is not up.
     *
     * A query rather than a flow, and polled by [TunnelService] rather than here. A `delay` loop
     * on the injected scope would never let `advanceUntilIdle()` finish, so every test of the
     * state machine would hang — and a refresh timer is a display concern anyway, not part of
     * the sequencing this class exists to own.
     */
    suspend fun currentStatistics(): List<PeerStatistics> =
        if (wireGuardUp) runCatching { wireGuard.statistics() }.getOrDefault(emptyList())
        else emptyList()

    /**
     * Invoked once the tunnel has come all the way down, with whether it ended in failure.
     *
     * A callback rather than a state observer because the service has to wait for the teardown
     * to finish before it stops itself — reacting to [state] alone would race the shutdown.
     */
    var onFinished: ((failed: Boolean) -> Unit)? = null

    /** The profile this run was started with, so a restart uses the same one. */
    private var runningProfile: Profile? = null
    private var wireGuardUp = false
    private var restartJob: Job? = null
    private var backoffMs = backoffStartMs

    /**
     * Starts the tunnel, resolving the profile on [scope] via [loadProfile].
     *
     * The move to [TunnelState.STARTING] happens before this returns, so the caller can raise a
     * foreground notification straight away — Android kills a service that takes its time.
     */
    fun start(loadProfile: suspend () -> Profile?) {
        if (_state.value.isActive) {
            log("start requested while already ${_state.value}")
            return
        }

        _lastError.value = null
        backoffMs = backoffStartMs
        _state.value = TunnelState.STARTING

        scope.launch {
            val profile = loadProfile()
            if (profile == null) {
                fail("No profile configured.")
                return@launch
            }
            runningProfile = profile
            _activeProfileName.value = profile.name
            _activeProfileTunnelled.value = profile.needsTransport

            profile.validationError()?.let { reason ->
                fail("Profile '${profile.name}' is incomplete: $reason")
                return@launch
            }

            bringUp(profile)
        }
    }

    fun stop() {
        if (_state.value == TunnelState.IDLE) {
            onFinished?.invoke(false)
            return
        }
        _state.value = TunnelState.STOPPING
        scope.launch {
            tearDown()
            _state.value = TunnelState.IDLE
            onFinished?.invoke(false)
        }
    }

    fun toggle(loadProfile: suspend () -> Profile?) {
        if (_state.value.isActive) stop() else start(loadProfile)
    }

    /**
     * Brings everything down without touching the state, for a service that is going away anyway.
     *
     * Suspending rather than fire-and-forget: the child process does not die with the app,
     * because Android does not reap it.
     */
    suspend fun shutdown() {
        tearDown()
        if (_state.value != TunnelState.FAILED) _state.value = TunnelState.IDLE
    }

    /** Called from the transport's reader thread once the process has terminated. */
    fun onTransportExited(exitCode: Int, requested: Boolean) {
        if (requested) {
            log("wstunnel stopped (exit code $exitCode)")
            return
        }
        log("wstunnel died unexpectedly (exit code $exitCode)")

        val profile = runningProfile
        if (profile == null || !_state.value.isActive) {
            fail("wstunnel exited unexpectedly with code $exitCode.")
            return
        }
        scheduleRestart(profile)
    }

    private suspend fun bringUp(profile: Profile) {
        if (profile.needsTransport) {
            if (!startTransport(profile)) return
            _state.value = TunnelState.WS_UP
        } else {
            log("profile '${profile.name}' runs direct, skipping wstunnel")
        }

        // Transport-only: the official WireGuard app drives the tunnel against our local
        // listener. This is the phase 1 arrangement and stays a supported way to run.
        if (!profile.managesWireGuard) {
            log(
                "no WireGuard config set - running as transport only, " +
                    "point the official app at ${profile.localBind}:${profile.localPort}"
            )
            return
        }

        try {
            wireGuard.up(profile)
            wireGuardUp = true
            _state.value = TunnelState.WG_UP
        } catch (e: TunnelException) {
            fail(e.message ?: "WireGuard failed to start.")
        } catch (e: Exception) {
            fail("WireGuard failed to start: ${e.message}")
        }
    }

    /** @return true if the transport reported its listener */
    private suspend fun startTransport(profile: Profile): Boolean {
        val orphans = runCatching { transport.killOrphans() }.getOrDefault(0)
        if (orphans > 0) log("cleaned up $orphans leftover process(es) from a previous run")

        try {
            transport.start(profile, ::onTransportExited)
        } catch (e: Exception) {
            fail(e.message ?: "Could not start wstunnel.")
            return false
        }

        // Wait for the listener rather than sleeping: bringing WireGuard up before the UDP
        // socket exists means the handshake fires into nothing.
        if (transport.awaitReady(readyTimeoutMs)) return true

        if (transport.isRunning) {
            fail(
                "wstunnel is running but did not report a UDP listener within " +
                    "${readyTimeoutMs / 1000} s. Check the log."
            )
        } else {
            fail("wstunnel exited during startup. Check the log.")
        }
        return false
    }

    /**
     * Restarts the transport with an exponential backoff.
     *
     * WireGuard is left up on purpose: its endpoint is loopback, so it picks straight back up
     * once wstunnel returns. Tearing the interface down would drop every connection over an
     * outage that is usually momentary.
     */
    private fun scheduleRestart(profile: Profile) {
        if (restartJob?.isActive == true) return

        _lastError.value = "Transport lost, reconnecting..."
        _state.value = TunnelState.DEGRADED

        restartJob = scope.launch {
            while (_state.value == TunnelState.DEGRADED) {
                val wait = backoffMs
                log("restarting wstunnel in ${wait / 1000}s")
                delay(wait)
                backoffMs = (backoffMs * 2).coerceAtMost(backoffMaxMs)

                // A stop request during the wait must not be overwritten by a late restart.
                if (_state.value != TunnelState.DEGRADED) return@launch

                runCatching { transport.killOrphans() }
                val restarted = runCatching {
                    transport.start(profile, ::onTransportExited)
                    transport.awaitReady(readyTimeoutMs)
                }.getOrDefault(false)

                if (restarted) {
                    log("transport is back")
                    _lastError.value = null
                    backoffMs = backoffStartMs
                    _state.value = if (wireGuardUp) TunnelState.WG_UP else TunnelState.WS_UP
                    return@launch
                }
                runCatching { transport.stop() }
            }
        }
    }

    private fun fail(message: String) {
        log(message)
        _lastError.value = message
        _state.value = TunnelState.FAILED
        scope.launch {
            tearDown()
            onFinished?.invoke(true)
        }
    }

    /** Reverse of the startup order: WireGuard first, then the transport underneath it. */
    private suspend fun tearDown() {
        restartJob?.cancel()
        restartJob = null
        if (wireGuardUp) {
            runCatching { wireGuard.down() }
            wireGuardUp = false
        }
        runCatching { transport.stop() }
    }
}
