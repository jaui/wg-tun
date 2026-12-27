package com.github.jaui.wgtun.service

import android.app.KeyguardManager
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
import com.github.jaui.wgtun.tunnel.LogBuffer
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

        /** The same, but anybody can press it who has the phone in their hands. */
        const val ACTION_STOP_FROM_NOTIFICATION =
            "com.github.jaui.wgtun.action.STOP_FROM_NOTIFICATION"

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

        /** Outlives the service, as what it finishes does. */
        private val teardown = Teardown()

        /**
         * The service whose tunnel the flows above are about.
         *
         * One that is still coming down behind the back of its successor must not publish over it.
         */
        @Volatile
        private var publisher: TunnelService? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var profiles: ProfileRepository
    private lateinit var orchestrator: TunnelOrchestrator
    private lateinit var networkWatch: NetworkWatch

    /** Constructed lazily — instantiating it loads the wireguard-go native library. */
    private val backend: GoBackend by lazy { GoBackend(this) }

    /**
     * Held for everything done to the notification, which then always gets the current state. It
     * is posted from several threads, and used to be left on "Connecting..." by whichever came
     * last.
     */
    private val notificationLock = Any()

    /** Guards against posting a notification while the service is not foreground. */
    private var foregrounded = false

    private val mainThread by lazy { Handler(Looper.getMainLooper()) }

    /** Stopping by this id leaves the service alone if another start is already on its way. */
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        publisher = this
        profiles = ProfileRepository(this)
        val settings = AppSettings(this)
        orchestrator = TunnelOrchestrator(
            transport = WstunnelTransport(WstunnelProcess(this)),
            wireGuard = GoBackendWireGuard(packageName, GoVpnBackend { backend }),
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
        networkWatch = NetworkWatch(this, orchestrator::onNetworkChanged).apply { start() }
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
            ACTION_STOP_FROM_NOTIFICATION -> stopFromNotification()
            else -> Log.w(TAG, "ignoring intent with action ${intent?.action}")
        }
        return START_NOT_STICKY
    }

    private fun stopFromNotification() {
        val isLocked = getSystemService(KeyguardManager::class.java).isDeviceLocked
        if (TunnelNotification.mayStop(Build.VERSION.SDK_INT, isLocked)) {
            orchestrator.stop()
            return
        }
        LogBuffer.appendInternal("not stopped from the lock screen, unlock the device first")
        // Started for nothing but this, if the tunnel had already ended.
        if (orchestrator.state.value == TunnelState.IDLE) stopSelf(lastStartId)
    }

    private fun handleStart(profileId: Long?, restart: Boolean) {
        // Both must happen synchronously in onStartCommand, or Android kills us for not going
        // foreground in time. The orchestrator moves to STARTING before start() returns, which
        // is what the notification below is built from.
        orchestrator.start(profileId, replace = restart) {
            teardown.await()
            if (profileId == null) profiles.currentActive() else profiles.byId(profileId)
        }
        synchronized(notificationLock) {
            foregrounded = true
            startForegroundCompat(buildNotification())
        }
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
                    publish { _state.value = next }
                    updateNotification()
                }
        }
        scope.launch { orchestrator.runningProfileId.collect { publish { _runningProfileId.value = it } } }
        scope.launch { orchestrator.lastError.collect { publish { _lastError.value = it } } }
        scope.launch { orchestrator.activeProfileName.collect { publish { _activeProfileName.value = it } } }
        pollStatistics()
    }

    private inline fun publish(write: () -> Unit) {
        if (publisher === this) write()
    }

    private fun updateNotification() = synchronized(notificationLock) {
        if (foregrounded && orchestrator.state.value != TunnelState.IDLE) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification())
        }
    }

    /**
     * Refreshes the peer counters while the tunnel is up.
     *
     * Lives here rather than in the orchestrator for two reasons. A `delay` loop on the
     * orchestrator's injected scope would keep `advanceUntilIdle()` from ever finishing, hanging
     * every test of the state machine. And a refresh timer is a display concern — the orchestrator
     * owns sequencing, not how often somebody wants to look at the result.
     *
     * Runs whether or not the detail screen is open: this is also what tells whether the server
     * has answered at all, and the notification says so. A UAPI read over a local socket every two
     * seconds costs next to nothing.
     */
    private fun pollStatistics() {
        scope.launch {
            while (true) {
                val next =
                    if (orchestrator.state.value.isActive) orchestrator.currentStatistics()
                    else emptyList()
                publish { _statistics.value = next }
                delay(TunnelOrchestrator.STATISTICS_INTERVAL_MS)
            }
        }
    }

    private fun stopForegroundAndSelf(keepNotification: Boolean = false) {
        synchronized(notificationLock) {
            // Detach rather than remove on failure: the notification carries the reason, and
            // tearing it down with the service would leave a tunnel that silently never came up.
            // Posted once more first, because after this nobody corrects it any more.
            if (keepNotification) {
                updateNotification()
                stopForeground(STOP_FOREGROUND_DETACH)
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                // Also the one an earlier service left behind, which is not this one's to remove.
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            }
            foregrounded = false
        }
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        // Android has just removed the notification, and it is not to come back.
        synchronized(notificationLock) { foregrounded = false }
        networkWatch.stop()
        teardown.run {
            orchestrator.shutdown()
            // Explicitly, not via the mirror: cancelling the scope below can outrun the collector,
            // and stale counters for a tunnel that is gone read as a running one.
            publish {
                _state.value = orchestrator.state.value
                _runningProfileId.value = orchestrator.runningProfileId.value
                _lastError.value = orchestrator.lastError.value
                _statistics.value = emptyList()
            }
            if (publisher === this@TunnelService) publisher = null
            // Not before: it would abandon a suspended teardown.
            scope.cancel()
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away must not leave the tunnel running invisibly. The service stays in
        // the foreground until it is down, and ends the way it does after any other stop.
        orchestrator.stop()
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
    private fun buildNotification(): Notification =
        TunnelNotification.build(
            context = this,
            state = orchestrator.state.value,
            profileName = orchestrator.activeProfileName.value,
            tunnelled = orchestrator.activeProfileTunnelled.value,
            lastError = orchestrator.lastError.value,
        )
}
