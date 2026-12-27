package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.Profile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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

    /**
     * Both callbacks belong to the process started by this call and to no other, so a straggler
     * from an earlier process can be told apart from the one that is running now.
     *
     * @param onProblem something the user has to act on although the process keeps running. Called
     *        again for as long as it lasts, and with null if it turns out to be over.
     * @param onRefused the server turns every connection down. The process does not pause
     *        between its attempts then, so it has to be stopped and started again later.
     * @throws Exception if the process could not be started at all
     */
    suspend fun start(
        profile: Profile,
        onProblem: (message: String?) -> Unit,
        onRefused: (message: String) -> Unit,
        onExit: (exitCode: Int, requested: Boolean) -> Unit,
    )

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
    /**
     * @param onDown invoked when the interface goes away without [down] having been called —
     *        another VPN app took over, or the user disconnected it in the system dialog
     */
    suspend fun up(profile: Profile, onDown: () -> Unit)

    /**
     * Puts up an interface that claims the same traffic as [profile] and forwards none of it.
     *
     * Replaces whatever [up] left behind and is released by [down].
     *
     * @throws Exception if it could not be established, in which case nothing is blocked
     */
    suspend fun block(profile: Profile, onDown: () -> Unit)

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
open class TunnelException(message: String) : Exception(message)

/**
 * Android took the VPN away while it was being set up, usually to give it to another app.
 *
 * Apart from every other failure because the VPN is not ours any more: bringing up anything after
 * this, a block included, would take it away from whoever has it now.
 */
class VpnLostException(message: String) : TunnelException(message)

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
 *
 * Calls arrive from several threads: the service's main thread, the coroutines on [scope], and
 * the transport's reader thread. Two rules keep them from stepping on each other. Every attempt
 * to run a tunnel is a [Run] of its own, and an event only counts while its run is the current
 * one. And every state change happens under [lock], together with the check that it still
 * applies — so a stop that arrives while WireGuard is coming up is not overwritten by the
 * success that follows it.
 *
 * @param blockOnFailure whether a tunnel that fails for good should keep its traffic blocked
 *        instead of releasing it. Read once per start.
 */
class TunnelOrchestrator(
    private val transport: Transport,
    private val wireGuard: WireGuard,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = LogBuffer::appendInternal,
    private val blockOnFailure: suspend () -> Boolean = { false },
    private val readyTimeoutMs: Long = READY_TIMEOUT_MS,
    private val backoffStartMs: Long = BACKOFF_START_MS,
    private val backoffMaxMs: Long = BACKOFF_MAX_MS,
    private val now: () -> Long = System::currentTimeMillis,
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

        /**
         * How many polls the device has to be without a network for that to mean anything. Ten
         * seconds: between Wi-Fi and mobile data there is often none for a moment.
         */
        private const val OFFLINE_POLLS = 5

        /** For connecting and shaking hands, on top of the pause wstunnel makes in between. */
        private const val ATTEMPT_MS = 20_000L

        const val NO_ANSWER = "The server does not answer, so nothing gets through. Traffic meant " +
            "for the tunnel is held back, not sent around it. Check the server and the keys in " +
            "this profile."

        /** Another peer does answer, so it is not all of the traffic. */
        fun noAnswerFrom(publicKeys: List<String>): String {
            val names = publicKeys.joinToString(", ") { it.take(8) + "…" }
            return "No answer from peer $names, so nothing gets through to it. Traffic meant for " +
                "it is held back, not sent around it. Check its endpoint and keys in this profile."
        }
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

    private val _runningProfileId = MutableStateFlow<Long?>(null)

    /**
     * Which profile the current [state] is about, or null when nothing has been started.
     *
     * Not the same as the profile marked active in the database: that one says what the next
     * start will use, and it can change while a tunnel is running. Kept after a failure, so the
     * reason can be shown next to the profile it belongs to.
     */
    val runningProfileId: StateFlow<Long?> = _runningProfileId.asStateFlow()

    /** Everything that belongs to one attempt to run one profile. Guarded by [lock]. */
    private class Run(var profileId: Long?, var backoffMs: Long, var previous: Run?) {
        var profile: Profile? = null
        var blockOnFailure = false

        /** Brings the tunnel up. */
        var job: Job? = null

        /** Set for as long as [restartJob] is responsible for getting the transport back. */
        var restarting = false
        var restartJob: Job? = null

        /** Which transport process is the current one; callbacks from any other are stale. */
        var attempt = 0
        var attemptExited = false

        /** When trouble was last reported, or null if there is none. */
        var problemAt: Long? = null

        /** What the server refusing us was reported as, until something gets through again. */
        var refusal: String? = null
        var transportUpAt = 0L

        /** Only what arrives after this proves that the server can be reached. */
        var doubtedAt = 0L

        /** By public key. Each on its own: one that answers says nothing about another. */
        val peers = mutableMapOf<String, PeerWatch>()

        /** What was last reported about peers that do not answer. */
        var noAnswer: String? = null

        /** Set before the attempt, not after: a cancelled `up` may have left an interface. */
        var wireGuardTouched = false
        var wireGuardUp = false

        /** The outcome is decided. Nothing that still happens in this run changes the state. */
        var ending = false

        /** Android took the blocking interface away, possibly before [block] was done with it. */
        var blockLost = false

        val teardown = Mutex()
        var tornDown = false
    }

    private val lock = Any()
    private var current: Run? = null

    /** Polls since the device lost its network, or null if it has one. Guarded by [lock]. */
    private var offlinePolls: Int? = null

    /**
     * Per-peer counters right now, or empty when WireGuard is not up.
     *
     * A query rather than a flow, and polled by [TunnelService] rather than here. A `delay` loop
     * on the injected scope would never let `advanceUntilIdle()` finish, so every test of the
     * state machine would hang — and a refresh timer is a display concern anyway, not part of
     * the sequencing this class exists to own.
     *
     * It is also where [TunnelState.CONNECTED] comes from, because the counters are the only
     * evidence there is. So it has to be called every [STATISTICS_INTERVAL_MS] while a tunnel is
     * up, whether or not anybody looks at the numbers.
     */
    suspend fun currentStatistics(): List<PeerStatistics> {
        val run = synchronized(lock) {
            current?.also { if (!it.ending) expireProblem(it) }?.takeIf { it.wireGuardUp }
        } ?: return emptyList()
        val statistics = runCatching { wireGuard.statistics() }.getOrDefault(emptyList())

        synchronized(lock) {
            if (current === run && !run.ending && statistics.isNotEmpty()) judge(run, statistics)
        }
        return statistics
    }

    /**
     * Decides from the peer counters whether the server can be reached. Called with [lock] held.
     *
     * Connected takes a peer that has answered and none that is being asked in vain. With several
     * peers the one that answers may be a side road, while the one all other traffic goes to is
     * gone.
     */
    private fun judge(run: Run, statistics: List<PeerStatistics>) {
        val isUp = _state.value == TunnelState.WG_UP || _state.value == TunnelState.CONNECTED
        var heard = false
        for (peer in statistics) {
            val watch = run.peers.getOrPut(peer.publicKey) { PeerWatch() }
            if (!isUp) watch.skip(peer) else if (watch.observe(peer, run.doubtedAt)) heard = true
        }
        if (!isUp) return

        if (heard) {
            // wstunnel itself says nothing when a connection it kept retrying finally succeeds.
            run.problemAt = null
            run.refusal = null
            run.backoffMs = backoffStartMs
        }
        val silent = run.peers.filterValues { it.isSilent }
        if (silent.isNotEmpty()) {
            _state.value = TunnelState.WG_UP
            if (silent.values.any { it.unanswered >= PeerWatch.UNANSWERED_POLLS }) {
                reportSilence(run, silent.keys.toList())
            }
        } else if (run.peers.values.any { it.hasAnswered }) {
            _lastError.value = null
            _state.value = TunnelState.CONNECTED
        }
        judgeNetwork(run, heard)
    }

    private fun reportSilence(run: Run, silent: List<String>) {
        val message =
            if (run.peers.values.any { it.hasAnswered }) noAnswerFrom(silent) else NO_ANSWER
        val shown = _lastError.value
        // Whatever else is already there is more precise.
        if (shown == message || (shown != null && shown != run.noAnswer)) return
        log(if (message == NO_ANSWER) "no answer from the server" else message)
        run.noAnswer = message
        _lastError.value = message
    }

    /**
     * Without a network nothing can be sent directly, so nothing goes unanswered either.
     *
     * Hearing from the server all the same means that it is reached in some way Android does not
     * count as a network, or that the last packet has only just been counted.
     */
    private fun judgeNetwork(run: Run, heard: Boolean) {
        val polls = offlinePolls ?: return
        offlinePolls = if (heard) 0 else polls + 1
        if (polls + 1 >= OFFLINE_POLLS && !heard && _state.value == TunnelState.CONNECTED) doubt(run)
    }

    /**
     * To be called when the device gets or loses a network the tunnel can run over.
     *
     * No reason to take "connected" back by itself, since WireGuard and wstunnel usually carry on
     * within a second. But if there is no answer now, it takes less time to believe it.
     *
     * Only for what is displayed: nothing is started or stopped because of it.
     *
     * @param available whether there still is a network
     */
    fun onNetworkChanged(available: Boolean) {
        synchronized(lock) {
            offlinePolls = if (available) null else offlinePolls ?: 0
            current?.peers?.values?.forEach { it.onNetworkChanged() }
        }
    }

    /** What got through so far says nothing about now. Called with [lock] held. */
    private fun doubt(run: Run) {
        run.doubtedAt = now()
        run.peers.values.forEach { it.doubt() }
        if (_state.value == TunnelState.CONNECTED) _state.value = TunnelState.WG_UP
    }

    /**
     * Drops a problem that has not been reported again for longer than wstunnel waits between two
     * attempts: the last one must have worked. Called with [lock] held.
     *
     * A transport-only profile has no handshake of its own to prove it with.
     */
    private fun expireProblem(run: Run) {
        val since = run.problemAt ?: return
        val pause = (run.profile?.connectionRetryMaxBackoffSec ?: 0) * 1000L + ATTEMPT_MS
        if (now() - since > pause) clearProblem(run)
    }

    private fun clearProblem(run: Run) {
        run.problemAt = null
        run.refusal = null
        // DEGRADED has its own reason on display, which is not over.
        if (_state.value != TunnelState.DEGRADED) _lastError.value = null
    }

    /**
     * Invoked once the tunnel has come all the way down, with whether it ended in failure.
     *
     * A callback rather than a state observer because the service has to wait for the teardown
     * to finish before it stops itself — reacting to [state] alone would race the shutdown.
     */
    var onFinished: ((failed: Boolean) -> Unit)? = null

    /**
     * Starts the tunnel, resolving the profile on [scope] via [loadProfile].
     *
     * The move to [TunnelState.STARTING] happens before this returns, so the caller can raise a
     * foreground notification straight away — Android kills a service that takes its time.
     *
     * Starting a different profile than the running one switches over: the old tunnel comes down
     * completely before the new one begins, because both may want the same local port.
     *
     * @param profileId the profile [loadProfile] is going to return, if known. Null means
     *        "whatever is active", which leaves a running tunnel alone.
     * @param replace restart even if this very profile is already running, to pick up an edit
     */
    fun start(
        profileId: Long? = null,
        replace: Boolean = false,
        loadProfile: suspend () -> Profile?,
    ) {
        val run = synchronized(lock) {
            val previous = current
            val sameProfile = profileId == null || profileId == previous?.profileId
            if (_state.value.isActive && sameProfile && !replace) {
                log("start requested while already ${_state.value}")
                return
            }

            previous?.ending = true
            val run = Run(profileId, backoffStartMs, previous)
            current = run
            _lastError.value = null
            _runningProfileId.value = profileId
            _state.value = TunnelState.STARTING

            // Lazy, so that no dispatcher can run it before the lock is released.
            run.job = scope.launch(start = CoroutineStart.LAZY) {
                // Not started before the last tunnel is completely gone: its teardown would
                // otherwise take the new process or interface with it.
                tearDownPrevious(run)
                load(run, loadProfile)?.let { bringUp(run, it) }
            }
            run
        }
        run.job?.start()
    }

    fun stop() {
        val run = synchronized(lock) {
            if (_state.value == TunnelState.STOPPING) return
            if (_state.value != TunnelState.IDLE) _state.value = TunnelState.STOPPING
            current?.also { it.ending = true }
        }
        if (run == null || _state.value == TunnelState.IDLE) {
            onFinished?.invoke(false)
            return
        }
        scope.launch {
            tearDown(run)
            // A start that came in meanwhile owns the state now, and the service with it.
            val stillOurs = synchronized(lock) {
                (current === run).also { if (it) settleIdle() }
            }
            if (stillOurs) onFinished?.invoke(false)
        }
    }

    /**
     * Brings everything down for a service that is going away anyway.
     *
     * Suspending rather than fire-and-forget: the child process does not die with the app,
     * because Android does not reap it. Also waits out a bring-up that is still in flight, which
     * could otherwise leave an interface behind that nobody owns.
     */
    suspend fun shutdown() {
        val run = synchronized(lock) {
            // Nobody may read "connected" while this is on its way.
            if (_state.value.isActive) _state.value = TunnelState.STOPPING
            current?.also { it.ending = true }
        }
        run?.let { tearDown(it) }
        synchronized(lock) {
            if (current === run && _state.value != TunnelState.FAILED) settleIdle()
        }
    }

    private fun settleIdle() {
        _state.value = TunnelState.IDLE
        _runningProfileId.value = null
    }

    /** @return the profile to run, or null if this has already been reported as a failure */
    private suspend fun load(run: Run, loadProfile: suspend () -> Profile?): Profile? {
        val profile = try {
            run.blockOnFailure = blockOnFailure()
            loadProfile()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(run, "The profile could not be loaded: ${e.message}")
            return null
        }
        if (profile == null) {
            fail(run, "No profile configured.")
            return null
        }

        val stillWanted = synchronized(lock) {
            if (run.ending) return@synchronized false
            run.profileId = profile.id
            _runningProfileId.value = profile.id
            _activeProfileName.value = profile.name
            _activeProfileTunnelled.value = profile.needsTransport
            true
        }
        if (!stillWanted) return null

        // The config as well, before anything is started: some of what is wrong with one would
        // otherwise come up as a tunnel that is connected and carries nothing.
        profile.startProblem()?.let { reason ->
            fail(run, "Profile '${profile.name}' is incomplete: $reason")
            return null
        }
        // Only from here on is there anything a failure could keep blocked.
        run.profile = profile
        return profile
    }

    private suspend fun bringUp(run: Run, profile: Profile) {
        if (profile.needsTransport) {
            if (!startTransport(run, profile)) return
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

        synchronized(lock) {
            if (run.ending) return
            run.wireGuardTouched = true
        }
        try {
            wireGuard.up(profile) { onWireGuardLost(run) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: TunnelException) {
            fail(run, e.message ?: "WireGuard failed to start.", mayBlock = e !is VpnLostException)
            return
        } catch (e: Exception) {
            fail(run, "WireGuard failed to start: ${e.message}")
            return
        }
        synchronized(lock) {
            if (run.ending) return
            run.wireGuardUp = true
            // DEGRADED stays DEGRADED: the transport died while WireGuard was coming up, and the
            // restart loop moves on to WG_UP once it is back.
            if (_state.value != TunnelState.DEGRADED) _state.value = TunnelState.WG_UP
        }
    }

    /** @return true if the transport is up and the state says so */
    private suspend fun startTransport(run: Run, profile: Profile): Boolean {
        val orphans = attempt(0) { transport.killOrphans() }
        if (orphans > 0) log("cleaned up $orphans leftover process(es) from a previous run")

        // Wait for the listener rather than sleeping: bringing WireGuard up before the UDP
        // socket exists means the handshake fires into nothing.
        val ready = try {
            launchTransport(run, profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(run, e.message ?: "Could not start wstunnel.")
            return false
        }

        synchronized(lock) {
            if (run.ending) return false
            if (ready && !run.attemptExited && transport.isRunning) {
                run.transportUpAt = now()
                _state.value = TunnelState.WS_UP
                return true
            }
        }

        if (!ready && transport.isRunning) {
            fail(
                run,
                "wstunnel is running but did not report a ${profile.proto} listener within " +
                    "${readyTimeoutMs / 1000} s. Check the log."
            )
        } else {
            fail(run, "wstunnel exited during startup. Check the log.")
        }
        return false
    }

    /** Starts one transport process. @return whether it reported its listener */
    private suspend fun launchTransport(run: Run, profile: Profile): Boolean {
        val attempt = synchronized(lock) {
            run.attemptExited = false
            run.problemAt = null
            ++run.attempt
        }
        transport.start(
            profile,
            onProblem = { message -> onTransportProblem(run, attempt, message) },
            onRefused = { message -> onTransportRefused(run, attempt, message) },
            onExit = { code, requested -> onTransportExited(run, attempt, code, requested) },
        )
        return transport.awaitReady(readyTimeoutMs)
    }

    /** Called from the transport's reader thread once a process has terminated. */
    private fun onTransportExited(run: Run, attempt: Int, exitCode: Int, requested: Boolean) {
        if (requested) {
            log("wstunnel stopped (exit code $exitCode)")
            return
        }
        log("wstunnel died unexpectedly (exit code $exitCode)")

        synchronized(lock) {
            if (current !== run || run.ending || attempt != run.attempt) return
            run.attemptExited = true
            // Whoever started this process is still waiting for it and will notice by itself.
            if (run.restarting || _state.value == TunnelState.STARTING) return
            scheduleRestart(run)
        }
    }

    private fun onTransportProblem(run: Run, attempt: Int, message: String?) {
        synchronized(lock) {
            if (current !== run || run.ending || attempt != run.attempt) return
            // DEGRADED already has a reason on display, and a more important one.
            if (_state.value == TunnelState.DEGRADED) return
            if (message == null) {
                if (run.problemAt != null) clearProblem(run)
                return
            }
            if (_lastError.value != message) log(message)
            run.problemAt = now()
            _lastError.value = message
            doubt(run)
        }
    }

    /**
     * The server answers and says no, usually because the path prefix is wrong.
     *
     * wstunnel then tries again without any pause, hundreds of times a second, which costs
     * battery and data and may get the device locked out. So the process goes, and comes back
     * with the backoff of an outage. WireGuard stays up meanwhile and holds the traffic.
     */
    private fun onTransportRefused(run: Run, attempt: Int, message: String) {
        synchronized(lock) {
            if (current !== run || run.ending || attempt != run.attempt) return
            // Somebody is still waiting for this process. It is not going to stop refusing us, and
            // this is called again.
            if (run.restarting || _state.value == TunnelState.STARTING) return
            log(message)
            // Not if this is just the next attempt of the same story.
            if (now() - run.transportUpAt > backoffMaxMs) run.backoffMs = backoffStartMs
            run.refusal = message
            run.problemAt = null
            // The end of this process is ours from here on, and no outage of its own.
            run.attempt++
            scheduleRestart(run, message, stopFirst = true)
        }
    }

    /**
     * The interface disappeared underneath us, which Android does when another VPN app starts or
     * the user disconnects it in the system dialog.
     *
     * A failure even with [blockOnFailure] set: the VPN slot is no longer ours to block with.
     */
    private fun onWireGuardLost(run: Run) = fail(
        run,
        "Android ended the VPN connection - another VPN app may have taken over. " +
            "Traffic no longer goes through the tunnel.",
        mayBlock = false,
    )

    /**
     * Restarts the transport with an exponential backoff. Called with [lock] held.
     *
     * WireGuard is left up on purpose: its endpoint is loopback, so it picks straight back up
     * once wstunnel returns. Tearing the interface down would drop every connection over an
     * outage that is usually momentary.
     */
    private fun scheduleRestart(
        run: Run,
        reason: String = "Transport lost, reconnecting...",
        stopFirst: Boolean = false,
    ) {
        val profile = run.profile ?: return
        _lastError.value = reason
        _state.value = TunnelState.DEGRADED
        run.restarting = true
        run.restartJob = scope.launch {
            if (stopFirst) attempt(Unit) { transport.stop() }
            while (true) {
                val wait = run.backoffMs
                log("restarting wstunnel in ${wait / 1000}s")
                delay(wait)
                run.backoffMs = (wait * 2).coerceAtMost(backoffMaxMs)

                attempt(0) { transport.killOrphans() }
                val restarted = attempt(false) { launchTransport(run, profile) }

                synchronized(lock) {
                    if (run.ending) return@launch
                    if (restarted && !run.attemptExited && transport.isRunning) {
                        log("transport is back")
                        // A listener is no sign that the server has changed its mind.
                        _lastError.value = run.refusal
                        if (run.refusal == null) run.backoffMs = backoffStartMs
                        else run.problemAt = now()
                        run.transportUpAt = now()
                        // Together with the state, so that a process dying right after this
                        // finds nobody responsible and schedules the next restart.
                        run.restarting = false
                        _state.value = if (run.wireGuardUp) TunnelState.WG_UP else TunnelState.WS_UP
                        doubt(run)
                        return@launch
                    }
                }
                attempt(Unit) { transport.stop() }
            }
        }
    }

    private fun fail(run: Run, message: String, mayBlock: Boolean = true) {
        val blockable = synchronized(lock) {
            if (current !== run || run.ending) return
            run.ending = true
            log(message)
            val profile = run.profile?.takeIf { mayBlock && run.blockOnFailure && it.managesWireGuard }
            // With something left to block, the state follows once that has worked: neither
            // "blocked" nor "failed, traffic is flowing" may be claimed ahead of time.
            if (profile == null) settleFailed(run, message)
            profile
        }
        scope.launch {
            if (blockable != null && block(run, blockable, message)) return@launch
            tearDown(run)
            val stillOurs = synchronized(lock) {
                // Stopped by the user in the meantime, who is told by whoever carries that out.
                // IDLE if that is already done.
                val stopped = _state.value == TunnelState.STOPPING || _state.value == TunnelState.IDLE
                (current === run && !stopped).also {
                    if (it && _state.value != TunnelState.FAILED) settleFailed(run, message)
                }
            }
            if (stillOurs) onFinished?.invoke(true)
        }
    }

    private fun settleFailed(run: Run, message: String) {
        // Whoever asked for a block has to know when there is none. A transport-only profile
        // carries no traffic of its own that could have been blocked.
        val expectedBlock = run.blockOnFailure && run.profile?.managesWireGuard != false
        _lastError.value = if (expectedBlock) "$message Traffic is NOT blocked." else message
        _state.value = TunnelState.FAILED
    }

    /**
     * Swaps the failed tunnel for an interface that swallows its traffic.
     *
     * @return false if that did not work, or is no longer wanted, and the run has to come down
     */
    private suspend fun block(run: Run, profile: Profile, message: String): Boolean =
        run.teardown.withLock {
            if (run.tornDown) return false
            run.job?.cancelAndJoin()
            run.restartJob?.cancelAndJoin()
            attempt(Unit) { transport.stop() }
            if (synchronized(lock) { current !== run || _state.value == TunnelState.STOPPING }) {
                return false
            }

            run.wireGuardTouched = true
            val lost = { onBlockLost(run) }
            try {
                wireGuard.block(profile, lost)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("could not block the traffic: ${e.message}")
                return false
            }
            synchronized(lock) {
                if (current !== run || _state.value == TunnelState.STOPPING) return false
                if (run.blockLost) {
                    log("the block was removed from outside")
                    return false
                }
                run.wireGuardUp = false
                _lastError.value = "$message Traffic is blocked until you switch the tunnel off."
                _state.value = TunnelState.BLOCKED
                log("traffic is blocked until the tunnel is switched off")
                true
            }
        }

    private fun onBlockLost(run: Run) {
        synchronized(lock) {
            if (current !== run) return
            run.blockLost = true
            // Not claimed yet, and [block] is not going to any more.
            if (_state.value != TunnelState.BLOCKED) return
            log("the block was removed from outside")
            settleFailed(run, "Android ended the VPN connection.")
        }
        scope.launch {
            tearDown(run)
            if (synchronized(lock) { current === run && _state.value == TunnelState.FAILED }) {
                onFinished?.invoke(true)
            }
        }
    }

    /**
     * Ends whatever [run] still has going, then undoes it in the reverse of the startup order:
     * WireGuard first, then the transport underneath it.
     *
     * Safe to call more than once; later callers wait for the first and then do nothing. Not
     * cancellable, because half a teardown leaves a VPN without a transport.
     */
    private suspend fun tearDown(run: Run): Unit = withContext(NonCancellable) {
        run.teardown.withLock {
            if (run.tornDown) return@withLock
            run.job?.cancelAndJoin()
            run.restartJob?.cancelAndJoin()
            // Usually long done, unless this run was stopped before it ever got going.
            tearDownPrevious(run)
            if (run.wireGuardTouched) {
                runCatching { wireGuard.down() }
                synchronized(lock) { run.wireGuardUp = false }
            }
            runCatching { transport.stop() }
            run.tornDown = true
        }
    }

    private suspend fun tearDownPrevious(run: Run) {
        run.previous?.let { tearDown(it) }
        run.previous = null
    }

    /** `runCatching` for suspending work: a cancelled coroutine has to end, not carry on. */
    private suspend fun <T> attempt(fallback: T, action: suspend () -> T): T = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.message?.let(log)
        fallback
    }
}
