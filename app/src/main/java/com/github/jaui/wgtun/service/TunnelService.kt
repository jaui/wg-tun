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
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.github.jaui.wgtun.tunnel.WgTunnel
import com.github.jaui.wgtun.tunnel.WstunnelProcess
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Brings up the active profile: the wstunnel transport first, then WireGuard on top of it.
 *
 * A plain foreground service — `GoBackend` supplies its own `VpnService`, so this one only
 * orchestrates and owns the notification.
 */
class TunnelService : Service() {

    companion object {
        private const val TAG = "TunnelService"

        const val ACTION_START = "com.github.jaui.wgtun.action.START"
        const val ACTION_STOP = "com.github.jaui.wgtun.action.STOP"
        const val ACTION_TOGGLE = "com.github.jaui.wgtun.action.TOGGLE"

        private const val CHANNEL_ID = "tunnel_status"
        private const val NOTIFICATION_ID = 1
        private const val READY_TIMEOUT_MS = 20_000L

        /** Process-level restart backoff, doubling from the first up to the cap. */
        private const val BACKOFF_START_MS = 2_000L
        private const val BACKOFF_MAX_MS = 60_000L

        private val _state = MutableStateFlow(TunnelState.IDLE)

        /**
         * Observed directly by the UI and the tile. A companion-level flow rather than a bound
         * service: with one service instance and read-only consumers, binding would add
         * lifecycle handling for nothing.
         */
        val state: StateFlow<TunnelState> = _state.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        private val _activeProfileName = MutableStateFlow<String?>(null)
        val activeProfileName: StateFlow<String?> = _activeProfileName.asStateFlow()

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
    private lateinit var wstunnel: WstunnelProcess
    private lateinit var profiles: ProfileRepository

    /** Constructed lazily — instantiating it loads the wireguard-go native library. */
    private val backend: GoBackend by lazy { GoBackend(this) }

    /** Recreated per start so each profile keeps its own interface name. */
    private var wgTunnel = WgTunnel()
    private var wireGuardUp = false

    /** The profile this run was started with, so a restart uses the same one. */
    private var runningProfile: Profile? = null

    private var restartJob: Job? = null
    private var backoffMs = BACKOFF_START_MS

    override fun onCreate() {
        super.onCreate()
        wstunnel = WstunnelProcess(this)
        profiles = ProfileRepository(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart()
            ACTION_STOP -> handleStop()
            ACTION_TOGGLE -> if (_state.value.isActive) handleStop() else handleStart()
            else -> Log.w(TAG, "ignoring intent with action ${intent?.action}")
        }
        return START_NOT_STICKY
    }

    private fun handleStart() {
        if (_state.value.isActive) {
            Log.i(TAG, "start requested while already ${_state.value}")
            return
        }

        _lastError.value = null
        backoffMs = BACKOFF_START_MS
        setState(TunnelState.STARTING)
        // Must happen synchronously in onStartCommand, or Android kills us for not going
        // foreground in time.
        startForegroundCompat(buildNotification(TunnelState.STARTING))

        scope.launch {
            val profile = profiles.currentActive()
            if (profile == null) {
                fail("No profile configured.")
                return@launch
            }
            runningProfile = profile
            _activeProfileName.value = profile.name

            profile.validationError()?.let { reason ->
                fail("Profile '${profile.name}' is incomplete: $reason")
                return@launch
            }

            bringUp(profile)
        }
    }

    private suspend fun bringUp(profile: Profile) {
        if (profile.needsTransport) {
            if (!startTransport(profile)) return
            setState(TunnelState.WS_UP, notify = true)
        } else {
            LogBuffer.appendInternal("profile '${profile.name}' runs direct, skipping wstunnel")
        }

        // Transport-only: the official WireGuard app drives the tunnel against our local
        // listener. This is the phase 1 arrangement and stays a supported way to run.
        if (!profile.managesWireGuard) {
            LogBuffer.appendInternal(
                "no WireGuard config set - running as transport only, " +
                    "point the official app at ${profile.localBind}:${profile.localPort}"
            )
            return
        }

        bringWireGuardUp(profile)
    }

    /** @return true if the transport reported its listener */
    private suspend fun startTransport(profile: Profile): Boolean {
        val orphans = wstunnel.killOrphans()
        if (orphans > 0) {
            LogBuffer.appendInternal("cleaned up $orphans leftover process(es) from a previous run")
        }

        try {
            wstunnel.start(profile, ::onProcessExit)
        } catch (e: Exception) {
            fail(e.message ?: "Could not start wstunnel.")
            return false
        }

        // Wait for the listener rather than sleeping: bringing WireGuard up before the UDP
        // socket exists means the handshake fires into nothing.
        val ready = withTimeoutOrNull(READY_TIMEOUT_MS) {
            runCatching { wstunnel.ready.await() }.isSuccess
        }

        return when {
            ready == true -> true
            wstunnel.isRunning -> {
                fail(
                    "wstunnel is running but did not report a UDP listener within " +
                        "${READY_TIMEOUT_MS / 1000} s. Check the log."
                )
                false
            }
            else -> {
                fail("wstunnel exited during startup. Check the log.")
                false
            }
        }
    }

    private fun bringWireGuardUp(profile: Profile) {
        val config = try {
            if (profile.tunnelEnabled) {
                WgConfigTransformer.tunnelled(
                    original = profile.wgConfigOriginal,
                    localPort = profile.localPort,
                    ownPackage = packageName,
                    mtu = profile.mtu,
                )
            } else {
                // Direct: the original config verbatim, endpoint and all. Nothing to rewrite,
                // because there is no local listener to point at and no loop to break.
                WgConfigTransformer.verbatim(profile.wgConfigOriginal)
            }
        } catch (e: BadConfigException) {
            fail("The WireGuard config could not be parsed: ${e.message}")
            return
        } catch (e: IllegalArgumentException) {
            fail(e.message ?: "The WireGuard config cannot be tunnelled.")
            return
        }

        if (profile.tunnelEnabled) {
            LogBuffer.appendInternal(
                "bringing WireGuard up: endpoint -> ${WgConfigTransformer.LOOPBACK}:" +
                    "${profile.localPort}, MTU ${profile.mtu}, excluding $packageName"
            )
        }

        try {
            wgTunnel = WgTunnel(WgTunnel.sanitiseName(profile.tunnelName))
            backend.setState(wgTunnel, Tunnel.State.UP, config)
            wireGuardUp = true
            setState(TunnelState.WG_UP, notify = true)
        } catch (e: BackendException) {
            fail(describe(e))
        } catch (e: Exception) {
            fail("WireGuard failed to start: ${e.message}")
        }
    }

    // -- failure and recovery -----------------------------------------------------------

    private fun onProcessExit(exitCode: Int, requested: Boolean) {
        if (requested) {
            LogBuffer.appendInternal("wstunnel stopped (exit code $exitCode)")
            return
        }
        LogBuffer.appendInternal("wstunnel died unexpectedly (exit code $exitCode)")

        val profile = runningProfile
        if (profile == null || !_state.value.isActive) {
            fail("wstunnel exited unexpectedly with code $exitCode.")
            return
        }
        scheduleRestart(profile)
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
        setState(TunnelState.DEGRADED, notify = true)

        restartJob = scope.launch {
            while (_state.value == TunnelState.DEGRADED) {
                val wait = backoffMs
                LogBuffer.appendInternal("restarting wstunnel in ${wait / 1000}s")
                delay(wait)
                backoffMs = (backoffMs * 2).coerceAtMost(BACKOFF_MAX_MS)

                if (_state.value != TunnelState.DEGRADED) return@launch

                runCatching { wstunnel.killOrphans() }
                val restarted = runCatching {
                    wstunnel.start(profile, ::onProcessExit)
                    withTimeoutOrNull(READY_TIMEOUT_MS) {
                        runCatching { wstunnel.ready.await() }.isSuccess
                    } == true
                }.getOrDefault(false)

                if (restarted) {
                    LogBuffer.appendInternal("transport is back")
                    _lastError.value = null
                    backoffMs = BACKOFF_START_MS
                    setState(
                        if (wireGuardUp) TunnelState.WG_UP else TunnelState.WS_UP,
                        notify = true,
                    )
                    return@launch
                }
                runCatching { wstunnel.stop() }
            }
        }
    }

    private fun fail(message: String) {
        Log.w(TAG, message)
        LogBuffer.appendInternal(message)
        _lastError.value = message
        setState(TunnelState.FAILED, notify = true)
        scope.launch {
            restartJob?.cancel()
            takeWireGuardDown()
            wstunnel.stop()
            // Detach rather than remove: the notification carries the reason, and tearing it
            // down with the service would leave a tunnel that silently never came up.
            stopForegroundAndSelf(keepNotification = true)
        }
    }

    private fun handleStop() {
        if (_state.value == TunnelState.IDLE) {
            stopSelf()
            return
        }
        setState(TunnelState.STOPPING, notify = true)
        scope.launch {
            restartJob?.cancel()
            takeWireGuardDown()
            wstunnel.stop()
            setState(TunnelState.IDLE)
            stopForegroundAndSelf()
        }
    }

    /** Reverse of the startup order: WireGuard first, then the transport underneath it. */
    private fun takeWireGuardDown() {
        if (!wireGuardUp) return
        runCatching { backend.setState(wgTunnel, Tunnel.State.DOWN, null) }
            .onFailure { Log.w(TAG, "could not bring WireGuard down", it) }
        wireGuardUp = false
    }

    private fun describe(e: BackendException): String = when (e.reason) {
        BackendException.Reason.VPN_NOT_AUTHORIZED ->
            "VPN permission was not granted. Open the app and confirm the system dialog."
        BackendException.Reason.UNABLE_TO_START_VPN ->
            "Android did not start the VPN service in time."
        BackendException.Reason.TUN_CREATION_ERROR ->
            "The TUN interface could not be created. Another VPN may be active."
        else -> "WireGuard failed to start (${e.reason})."
    }

    private fun stopForegroundAndSelf(keepNotification: Boolean = false) {
        stopForeground(if (keepNotification) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun setState(next: TunnelState, notify: Boolean = false) {
        _state.value = next
        if (notify) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(next))
        }
    }

    override fun onDestroy() {
        restartJob?.cancel()
        takeWireGuardDown()
        // The child process does not die with us -- Android does not reap it.
        wstunnel.stop()
        scope.cancel()
        if (_state.value != TunnelState.FAILED) _state.value = TunnelState.IDLE
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away must not leave the tunnel running invisibly.
        restartJob?.cancel()
        takeWireGuardDown()
        wstunnel.stop()
        _state.value = TunnelState.IDLE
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
            TunnelState.FAILED -> _lastError.value ?: "Failed"
        }
        val title = _activeProfileName.value?.let { "wg-tun - $it" } ?: getString(R.string.app_name)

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
