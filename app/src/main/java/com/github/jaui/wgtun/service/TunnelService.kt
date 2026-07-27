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
import com.github.jaui.wgtun.data.SettingsRepository
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.tunnel.WstunnelProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the wstunnel child process alive for as long as the tunnel is meant to be up.
 *
 * A plain foreground service for now. In phase 2 this becomes a `VpnService` and gains the
 * WireGuard `GoBackend`; the foreground-service plumbing does not have to change for that,
 * which is why `specialUse` was picked as the type from the start.
 */
class TunnelService : Service() {

    companion object {
        private const val TAG = "TunnelService"

        const val ACTION_START = "com.github.jaui.wgtun.action.START"
        const val ACTION_STOP = "com.github.jaui.wgtun.action.STOP"

        private const val CHANNEL_ID = "tunnel_status"
        private const val NOTIFICATION_ID = 1
        private const val READY_TIMEOUT_MS = 20_000L

        private val _state = MutableStateFlow(TunnelState.IDLE)

        /**
         * Observed directly by the UI. A companion-level flow rather than a bound service:
         * with exactly one service instance and a read-only consumer, binding would add
         * lifecycle handling for nothing.
         */
        val state: StateFlow<TunnelState> = _state.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, TunnelService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TunnelService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var wstunnel: WstunnelProcess
    private lateinit var settings: SettingsRepository

    override fun onCreate() {
        super.onCreate()
        wstunnel = WstunnelProcess(this)
        settings = SettingsRepository(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart()
            ACTION_STOP -> handleStop()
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
        setState(TunnelState.STARTING)
        // Must happen synchronously in onStartCommand, or Android kills us for not going
        // foreground in time.
        startForegroundCompat(buildNotification(TunnelState.STARTING))

        scope.launch {
            val config = settings.current()

            config.validationError()?.let { reason ->
                fail("Configuration is incomplete: $reason")
                return@launch
            }

            val orphans = wstunnel.killOrphans()
            if (orphans > 0) {
                LogBuffer.appendInternal("cleaned up $orphans leftover process(es) from a previous run")
            }

            try {
                wstunnel.start(config, ::onProcessExit)
            } catch (e: Exception) {
                fail(e.message ?: "Could not start wstunnel.")
                return@launch
            }

            // Wait for the listener instead of sleeping: phase 2 brings WireGuard up right here,
            // and starting it before the UDP socket exists means no handshake.
            val ready = withTimeoutOrNull(READY_TIMEOUT_MS) {
                runCatching { wstunnel.ready.await() }.isSuccess
            }

            when {
                ready == true -> setState(TunnelState.RUNNING, notify = true)
                wstunnel.isRunning -> fail(
                    "wstunnel is running but did not report a UDP listener within " +
                        "${READY_TIMEOUT_MS / 1000} s. Check the log."
                )
                else -> fail("wstunnel exited during startup. Check the log.")
            }
        }
    }

    private fun onProcessExit(exitCode: Int, requested: Boolean) {
        if (requested) {
            LogBuffer.appendInternal("wstunnel stopped (exit code $exitCode)")
            return
        }
        // Phase 4 turns this into a backoff restart (the DEGRADED state).
        LogBuffer.appendInternal("wstunnel died unexpectedly (exit code $exitCode)")
        fail("wstunnel exited unexpectedly with code $exitCode.")
    }

    private fun handleStop() {
        if (_state.value == TunnelState.IDLE) {
            stopSelf()
            return
        }
        setState(TunnelState.STOPPING, notify = true)
        scope.launch {
            wstunnel.stop()
            setState(TunnelState.IDLE)
            stopForegroundAndSelf()
        }
    }

    private fun fail(message: String) {
        Log.w(TAG, message)
        LogBuffer.appendInternal(message)
        _lastError.value = message
        setState(TunnelState.FAILED, notify = true)
        scope.launch {
            wstunnel.stop()
            // Detach rather than remove: the notification carries the reason for the failure,
            // and tearing it down with the service would leave the user with a tunnel that
            // silently never came up.
            stopForegroundAndSelf(keepNotification = true)
        }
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
        // The child process does not die with us -- Android does not reap it.
        wstunnel.stop()
        scope.cancel()
        if (_state.value != TunnelState.FAILED) _state.value = TunnelState.IDLE
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away must not leave the tunnel running invisibly.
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
            TunnelState.RUNNING -> "Transport up - local UDP listener ready"
            TunnelState.STOPPING -> "Shutting down..."
            TunnelState.FAILED -> _lastError.value ?: "Failed"
        }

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
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setOngoing(state.isActive)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Stop", stopIntent).build()
            )
            .build()
    }
}
