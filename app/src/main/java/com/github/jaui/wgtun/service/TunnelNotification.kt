package com.github.jaui.wgtun.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.github.jaui.wgtun.MainActivity
import com.github.jaui.wgtun.R
import com.github.jaui.wgtun.tunnel.TunnelState

/**
 * The ongoing notification, and the words on it.
 *
 * Split out of [TunnelService] so [statusText] can be tested at all: the service needs a device,
 * the sentence it shows does not. That sentence had said "running through wstunnel" for every
 * connection, including profiles that bypass wstunnel entirely — the quick-settings tile got it
 * right only because its wording is generic.
 */
internal object TunnelNotification {

    const val CHANNEL_ID = "tunnel_status"
    const val NOTIFICATION_ID = 1

    /**
     * What the tunnel is doing, in one line.
     *
     * @param tunnelled whether the running profile goes through wstunnel. A direct profile is a
     *        plain WireGuard connection and must not be described as anything else.
     * @param lastError the reason for [TunnelState.FAILED] and [TunnelState.BLOCKED]. In a state
     *        that otherwise reads as success it is the reason why nothing gets through anyway,
     *        and "Connected" would be the wrong thing to say.
     */
    fun statusText(state: TunnelState, tunnelled: Boolean, lastError: String?): String =
        when (state) {
            TunnelState.IDLE -> "Not connected"
            TunnelState.STARTING ->
                if (tunnelled) "Connecting to the wstunnel server..." else "Connecting..."
            TunnelState.WS_UP -> lastError ?: "Transport up - waiting for the WireGuard app"
            TunnelState.WG_UP -> lastError
                ?: if (tunnelled) "Waiting for the server to answer through wstunnel"
                else "Waiting for the server to answer - WireGuard direct"
            TunnelState.CONNECTED -> lastError
                ?: if (tunnelled) "Connected - WireGuard running through wstunnel"
                else "Connected - WireGuard direct, wstunnel bypassed"
            // Only reachable with a transport, so no direct-mode variant is needed: a profile
            // that never started wstunnel has none to lose.
            TunnelState.DEGRADED -> lastError ?: "Transport lost, reconnecting..."
            TunnelState.BLOCKED ->
                lastError ?: "Tunnel failed - traffic is blocked until you switch it off"
            TunnelState.STOPPING -> "Shutting down..."
            TunnelState.FAILED -> lastError ?: "Failed"
        }

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun build(
        context: Context,
        state: TunnelState,
        profileName: String?,
        tunnelled: Boolean,
        lastError: String?,
    ): Notification {
        val text = statusText(state, tunnelled, lastError)
        val title = profileName?.let { "wg-tun - $it" } ?: context.getString(R.string.app_name)

        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            context,
            1,
            Intent(context, TunnelService::class.java)
                .setAction(TunnelService.ACTION_STOP_FROM_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setOngoing(state.isActive)
            .setOnlyAlertOnce(true)
        // What is left after a failure is a message. There is nothing to stop any more.
        if (!state.isActive) return builder.build()

        return builder
            .addAction(
                Notification.Action.Builder(
                    null as android.graphics.drawable.Icon?,
                    "Stop",
                    stopIntent,
                ).apply {
                    // The lock screen shows this as well, and whoever holds the phone could take
                    // its traffic out of the tunnel. See [mayStop] for what cannot do this yet.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setAuthenticationRequired(true)
                    }
                }.build()
            )
            .build()
    }

    /**
     * Whether the notification's "Stop" may be carried out.
     *
     * Since Android 12 the system has the device unlocked first. Before, it passes the tap on
     * from the lock screen, and it has to be refused here.
     */
    fun mayStop(sdk: Int, isDeviceLocked: Boolean): Boolean =
        sdk >= Build.VERSION_CODES.S || !isDeviceLocked
}
