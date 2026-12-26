package com.github.jaui.wgtun.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.github.jaui.wgtun.data.AppSettings
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.github.jaui.wgtun.tunnel.TunnelOrchestrator
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.tunnel.WstunnelProcess
import com.wireguard.android.backend.GoBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Brings up the active profile: the wstunnel transport first, then WireGuard on top of it.
 *
 * A plain foreground service — `GoBackend` supplies its own `VpnService`, so this one only
 * takes intents, owns the notification, and hands the actual sequencing to
 * [TunnelOrchestrator], which is testable precisely because it knows nothing about Android.
 */
class TunnelService : Service() {

    companion object {
        private const val TAG = "TunnelService"

        const val ACTION_START = "com.github.jaui.wgtun.action.START"
        const val ACTION_STOP = "com.github.jaui.wgtun.action.STOP"

        /** Which profile to start. Without it, the one marked active is used. */
        private const val EXTRA_PROFILE_ID = "com.github.jaui.wgtun.extra.PROFILE_ID"

        /** Start over even if that profile is already running, to pick up an edit. */
        private const val EXTRA_RESTART = "com.github.jaui.wgtun.extra.RESTART"

        private const val NOTIFICATION_ID = TunnelNotification.NOTIFICATION_ID

        private val _state = MutableStateFlow(TunnelState.IDLE)

        /**
         * Observed directly by the UI and the tile. A companion-level flow rather than a bound
         * service: with one service instance and read-only consumers, binding would add
         * lifecycle handling for nothing.
         *
         * Mirrors the orchestrator's flow, which only exists while a service does — these outlive
         * it so that a FAILED tunnel still has a reason to show after the service has stopped.
         */
        val state: StateFlow<TunnelState> = _state.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        private val _activeProfileName = MutableStateFlow<String?>(null)
        val activeProfileName: StateFlow<String?> = _activeProfileName.asStateFlow()

        private val _runningProfileId = MutableStateFlow<Long?>(null)

        /**
         * The profile [state] and [lastError] are about, or null when nothing was started.
         *
         * Which one is running is not the same question as which one is marked active: the mark
         * can move while a tunnel is up, and used to take the "connected" switch with it.
         */
        val runningProfileId: StateFlow<Long?> = _runningProfileId.asStateFlow()

        private val _statistics = MutableStateFlow<List<PeerStatistics>>(emptyList())

        /**
         * Per-peer counters while the tunnel is up, empty otherwise.
         *
         * Unlike [state] and [lastError] this is *not* meant to outlive the service: counters
         * from a tunnel that is no longer running would be worse than none at all.
         */
        val statistics: StateFlow<List<PeerStatistics>> = _statistics.asStateFlow()

        /**
         * @param profileId the profile to start; if another one is running it is stopped first.
         *        Null for the active one.
         * @param restart also restart that profile if it is the one already running
         */
        fun start(context: Context, profileId: Long? = null, restart: Boolean = false) {
            val intent = Intent(context, TunnelService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESTART, restart)
            profileId?.let { intent.putExtra(EXTRA_PROFILE_ID, it) }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TunnelService::class.java).setAction(ACTION_STOP))
        }

        /** @return false if the tunnel is still not down after [STOP_TIMEOUT_MS] */
        suspend fun stopAndAwait(context: Context): Boolean {
            stop(context)
            return withTimeoutOrNull(STOP_TIMEOUT_MS) {
                state.first { !it.isActive && it != TunnelState.STOPPING }
            } != null
        }

        private const val STOP_TIMEOUT_MS = 10_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var profiles: ProfileRepository
    private lateinit var orchestrator: TunnelOrchestrator

    /** Constructed lazily — instantiating it loads the wireguard-go native library. */
    private val backend: GoBackend by lazy { GoBackend(this) }

    /** Guards against posting a notification before the service is allowed to be foreground. */
    @Volatile
    private var foregrounded = false

    private val mainThread by lazy { Handler(Looper.getMainLooper()) }

    /** Stopping by this id leaves the service alone if another start is already on its way. */
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        profiles = ProfileRepository(this)
        val settings = AppSettings(this)
        orchestrator = TunnelOrchestrator(
            transport = WstunnelTransport(WstunnelProcess(this)),
            wireGuard = GoBackendWireGuard(packageName) { backend },
            scope = scope,
            blockOnFailure = { settings.blockOnFailure.first() },
        ).apply {
            // On the main thread, where starts arrive too: a tunnel that is started while the
            // previous one is still reporting its end must not lose its service to that.
            onFinished = { failed ->
                mainThread.post {
                    val state = orchestrator.state.value
                    if (!state.isActive && state != TunnelState.STOPPING) {
                        stopForegroundAndSelf(keepNotification = failed)
                    }
                }
            }
        }
        TunnelNotification.createChannel(this)
        mirrorOrchestratorState()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> handleStart(
                profileId = intent.getLongExtra(EXTRA_PROFILE_ID, 0L).takeIf { it != 0L },
                restart = intent.getBooleanExtra(EXTRA_RESTART, false),
            )
            ACTION_STOP -> orchestrator.stop()
            else -> Log.w(TAG, "ignoring intent with action ${intent?.action}")
        }
        return START_NOT_STICKY
    }

    private fun handleStart(profileId: Long?, restart: Boolean) {
        // Both must happen synchronously in onStartCommand, or Android kills us for not going
        // foreground in time. The orchestrator moves to STARTING before start() returns, which
        // is what the notification below is built from.
        foregrounded = true
        orchestrator.start(profileId, replace = restart) {
            if (profileId == null) profiles.currentActive() else profiles.byId(profileId)
        }
        startForegroundCompat(buildNotification(orchestrator.state.value))
    }

    /**
     * Republishes the orchestrator's flows on the companion, and keeps the notification in step.
     *
     * IDLE is deliberately not notified: it only ever means the service is on its way out, and
     * posting a "Not connected" notification just to remove it again would flicker.
     */
    private fun mirrorOrchestratorState() {
        scope.launch {
            // The error as well as the state: a transport that is up but cannot get through
            // changes the former without the latter.
            combine(orchestrator.state, orchestrator.lastError) { state, _ -> state }
                .collect { next ->
                    _state.value = next
                    if (foregrounded && next != TunnelState.IDLE) {
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIFICATION_ID, buildNotification(next))
                    }
                }
        }
        scope.launch { orchestrator.runningProfileId.collect { _runningProfileId.value = it } }
        scope.launch { orchestrator.lastError.collect { _lastError.value = it } }
        scope.launch { orchestrator.activeProfileName.collect { _activeProfileName.value = it } }
        pollStatistics()
    }

    /**
     * Refreshes the peer counters while the tunnel is up.
     *
     * Lives here rather than in the orchestrator for two reasons. A `delay` loop on the
     * orchestrator's injected scope would keep `advanceUntilIdle()` from ever finishing, hanging
     * every test of the state machine. And a refresh timer is a display concern — the orchestrator
     * owns sequencing, not how often somebody wants to look at the result.
     *
     * Runs whether or not the detail screen is open. A UAPI read over a local socket every two
     * seconds costs far less than knowing whether anybody is watching would.
     */
    private fun pollStatistics() {
        scope.launch {
            while (true) {
                _statistics.value =
                    if (orchestrator.state.value == TunnelState.WG_UP ||
                        orchestrator.state.value == TunnelState.DEGRADED
                    ) {
                        orchestrator.currentStatistics()
                    } else {
                        emptyList()
                    }
                delay(TunnelOrchestrator.STATISTICS_INTERVAL_MS)
            }
        }
    }

    private fun stopForegroundAndSelf(keepNotification: Boolean = false) {
        // Detach rather than remove on failure: the notification carries the reason, and tearing
        // it down with the service would leave a tunnel that silently never came up.
        stopForeground(if (keepNotification) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        foregrounded = false
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        // Blocking on purpose: the child process does not die with us, because Android does not
        // reap it, and cancelling the scope below would abandon a suspended teardown.
        runBlocking { orchestrator.shutdown() }
        _state.value = orchestrator.state.value
        _runningProfileId.value = orchestrator.runningProfileId.value
        _lastError.value = orchestrator.lastError.value
        // Explicitly, not via the mirror: cancelling the scope below can outrun the collector,
        // and stale counters for a tunnel that is gone read as a running one.
        _statistics.value = emptyList()
        scope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away must not leave the tunnel running invisibly.
        runBlocking { orchestrator.shutdown() }
        _state.value = TunnelState.IDLE
        _runningProfileId.value = null
        _statistics.value = emptyList()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    // -- notifications ------------------------------------------------------------------

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** Whatever the orchestrator currently knows, in notification form. */
    private fun buildNotification(state: TunnelState): Notification =
        TunnelNotification.build(
            context = this,
            state = state,
            profileName = orchestrator.activeProfileName.value,
            tunnelled = orchestrator.activeProfileTunnelled.value,
            lastError = orchestrator.lastError.value,
        )
}
