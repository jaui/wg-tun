package com.github.jaui.wgtun.service

import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.github.jaui.wgtun.MainActivity
import com.github.jaui.wgtun.R
import com.github.jaui.wgtun.tunnel.TunnelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * Quick-settings tile that toggles the active profile.
 *
 * The tile only reflects state and asks the service to flip it; it never talks to wstunnel or
 * WireGuard itself. If VPN consent has not been granted yet the tile cannot obtain it — that
 * needs an Activity — so it opens the app instead of failing silently.
 */
class TunnelTileService : TileService() {

    private var scope: CoroutineScope? = null
    private var observer: Job? = null

    /**
     * The tile is only bound while the shade is open, so the state observer is started and
     * stopped with it rather than living for the process.
     */
    override fun onStartListening() {
        super.onStartListening()
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = newScope
        observer = newScope.launch {
            combine(
                TunnelService.state,
                TunnelService.activeProfileName,
            ) { state, name -> state to name }
                .onEach { (state, name) -> render(state, name) }
                .collect {}
        }
    }

    override fun onStopListening() {
        observer?.cancel()
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()

        // GoBackend can only fail with VPN_NOT_AUTHORIZED from here, and a tile cannot show the
        // consent dialog. Send the user to the app the first time round instead.
        if (VpnService.prepare(this) != null && !TunnelService.state.value.isActive) {
            openApp()
            return
        }
        TunnelService.toggle(this)
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                android.app.PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    android.app.PendingIntent.FLAG_IMMUTABLE,
                )
            )
        } else {
            // Deprecated only because API 34 replaced it with the PendingIntent overload, which
            // does not exist below 34. For minSdk 26 this is the correct call, not a leftover.
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun render(state: TunnelState, profileName: String?) {
        val tile = qsTile ?: return

        tile.state = when {
            state.isBusy || state == TunnelState.DEGRADED -> Tile.STATE_UNAVAILABLE
            state.isActive -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = profileName ?: getString(R.string.app_name)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_notification)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (state) {
                TunnelState.IDLE -> "Off"
                TunnelState.STARTING -> "Connecting"
                TunnelState.WS_UP -> "Transport up"
                TunnelState.WG_UP -> "Connected"
                TunnelState.DEGRADED -> "Reconnecting"
                TunnelState.STOPPING -> "Stopping"
                TunnelState.FAILED -> "Failed"
            }
        }
        tile.updateTile()
    }
}
