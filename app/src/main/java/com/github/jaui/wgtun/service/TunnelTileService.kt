package com.github.jaui.wgtun.service

import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.github.jaui.wgtun.MainActivity
import com.github.jaui.wgtun.R
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.tunnel.TunnelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Quick-settings tile that switches the active profile on and off.
 *
 * The tile only reflects state and asks the service to change it; it never talks to wstunnel or
 * WireGuard itself. If VPN consent has not been granted yet the tile cannot obtain it — that
 * needs an Activity — so it opens the app instead of failing silently.
 */
class TunnelTileService : TileService() {

    /** As long as the service: a tap has to be carried out even if the shade closes on it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val profiles by lazy { ProfileRepository(this) }
    private var observer: Job? = null

    /**
     * The tile is only bound while the shade is open, so the state observer is started and
     * stopped with it rather than living for the process.
     */
    override fun onStartListening() {
        super.onStartListening()
        observer?.cancel()
        observer = scope.launch {
            combine(
                TunnelService.state,
                TunnelService.activeProfileName,
                profiles.activeProfile,
            ) { state, runningName, next ->
                // The name of what a tap will affect: the tunnel that is up, or else the one
                // that would be started. The last one to have run is neither.
                state to if (state.isActive || state.isBusy) runningName else next?.name
            }.collect { (state, name) -> render(state, name) }
        }
    }

    override fun onStopListening() {
        observer?.cancel()
        observer = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        scope.launch {
            val action = TileAction.of(
                state = TunnelService.state.value,
                managesWireGuard = managesWireGuard(),
                isLocked = isLocked && isSecure,
                hasVpnConsent = { VpnService.prepare(this@TunnelTileService) == null },
            )
            when (action) {
                TileAction.NONE -> Unit
                TileAction.STOP -> TunnelService.stop(this@TunnelTileService)
                TileAction.UNLOCK_THEN_STOP ->
                    unlockAndRun { TunnelService.stop(this@TunnelTileService) }
                TileAction.START -> TunnelService.start(this@TunnelTileService)
                TileAction.OPEN_APP -> openApp()
            }
        }
    }

    /**
     * Null as well if the database cannot be read. Unhandled, that would end the process and the
     * tunnel with it, just because somebody wanted to switch it off.
     */
    private suspend fun managesWireGuard(): Boolean? = try {
        profiles.currentActive()?.managesWireGuard
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LogBuffer.appendInternal("the tile could not read the profiles: ${e.message}")
        null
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
            // Everything else has to stay tappable. DEGRADED above all: WireGuard is up without a
            // transport then, and switching it off may be the only way back online.
            state.isBusy -> Tile.STATE_UNAVAILABLE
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
                TunnelState.WG_UP -> "No answer yet"
                TunnelState.CONNECTED -> "Connected"
                TunnelState.DEGRADED -> "Reconnecting"
                TunnelState.BLOCKED -> "Traffic blocked"
                TunnelState.STOPPING -> "Stopping"
                TunnelState.FAILED -> "Failed"
            }
        }
        tile.updateTile()
    }
}
