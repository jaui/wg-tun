package com.github.jaui.wgtun.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.github.jaui.wgtun.MainActivity
import com.github.jaui.wgtun.R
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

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
        const val ACTION_TOGGLE = "com.github.jaui.wgtun.action.TOGGLE"

        private const val CHANNEL_ID = "tunnel_status"
        private const val NOTIFICATION_ID = 1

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

        private val _statistics = MutableStateFlow<List<PeerStatistics>>(emptyList())

        /**
         * Per-peer counters while the tunnel is up, empty otherwise.
         *
         * Unlike [state] and [lastError] this is *not* meant to outlive the service: counters
         * from a tunnel that is no longer running would be worse than none at all.
         */
        val statistics: StateFlow<List<PeerStatistics>> = _statistics.asStateFlow()

        fun start(context: Context) = send(context, ACTION_START, foreground = true)
        fun stop(context: Context) = send(context, ACTION_STOP, foreground = false)

        /** Used by the quick-settings tile, which only knows "the other way round". */
        fun toggle(context: Context) = send(context, ACTION_TOGGLE, foreground = true)

        private fun send(context: Context, action: String, foreground: Boolean) {
            val intent = Intent(context, TunnelService::class.java).setAction(action)
            if (foreground) context.startForegroundService(intent) else context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var profiles: ProfileRepository
    private lateinit var orchestrator: TunnelOrchestrator

    /** Constructed lazily — instantiating it loads the wireguard-go native library. */
    private val backend: GoBackend by lazy { GoBackend(this) }

    /** Guards against posting a notification before the service is allowed to be foreground. */
    private var foregrounded = false

    override fun onCreate() {
        super.onCreate()
        profiles = ProfileRepository(this)
        orchestrator = TunnelOrchestrator(
            transport = WstunnelTransport(WstunnelProcess(this)),
            wireGuard = GoBackendWireGuard(packageName) { backend },
            scope = scope,
        ).apply {
            onFinished = { failed -> stopForegroundAndSelf(keepNotification = failed) }
        }
        createNotificationChannel()
        mirrorOrchestratorState()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart()
            ACTION_STOP -> orchestrator.stop()
            ACTION_TOGGLE -> if (orchestrator.state.value.isActive) orchestrator.stop() else handleStart()
            else -> Log.w(TAG, "ignoring intent with action ${intent?.action}")
        }
        return START_NOT_STICKY
    }

    private fun handleStart() {
        // Both must happen synchronously in onStartCommand, or Android kills us for not going
        // foreground in time. The orchestrator moves to STARTING before start() returns, which
        // is what the notification below is built from.
        foregrounded = true
        orchestrator.start { profiles.currentActive() }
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
            orchestrator.state.collect { next ->
                _state.value = next
                if (foregrounded && next != TunnelState.IDLE) {
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification(next))
                }
            }
        }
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
        stopSelf()
    }

    override fun onDestroy() {
        // Blocking on purpose: the child process does not die with us, because Android does not
        // reap it, and cancelling the scope below would abandon a suspended teardown.
        runBlocking { orchestrator.shutdown() }
        _state.value = orchestrator.state.value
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

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(state: TunnelState): Notification {
        val text = when (state) {
            TunnelState.IDLE -> "Not connected"
            TunnelState.STARTING -> "Connecting to the wstunnel server..."
            TunnelState.WS_UP -> "Transport up - waiting for the WireGuard app"
            TunnelState.WG_UP -> "Connected - WireGuard running through wstunnel"
            TunnelState.DEGRADED -> "Transport lost, reconnecting..."
            TunnelState.STOPPING -> "Shutting down..."
            TunnelState.FAILED -> orchestrator.lastError.value ?: "Failed"
        }
        val title = orchestrator.activeProfileName.value?.let { "wg-tun - $it" }
            ?: getString(R.string.app_name)

        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TunnelService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setOngoing(state.isActive)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    null as android.graphics.drawable.Icon?,
                    "Stop",
                    stopIntent,
                ).build()
            )
            .build()
    }
}
