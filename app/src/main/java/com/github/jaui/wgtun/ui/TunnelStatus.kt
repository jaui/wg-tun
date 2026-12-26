package com.github.jaui.wgtun.ui

import com.github.jaui.wgtun.tunnel.TunnelState

/** What a running profile is doing, in the words both the list and the detail view use. */
internal fun tunnelStatus(state: TunnelState, lastError: String?): String? = when (state) {
    TunnelState.IDLE -> null
    TunnelState.STARTING -> "Connecting…"
    // An error in these means that nothing gets through although everything is up.
    TunnelState.WS_UP -> lastError ?: "Transport up — waiting for the WireGuard app"
    TunnelState.WG_UP -> lastError ?: "Waiting for the server…"
    TunnelState.CONNECTED -> lastError ?: "Connected"
    TunnelState.DEGRADED -> lastError ?: "Transport lost, reconnecting…"
    TunnelState.BLOCKED -> lastError ?: "Tunnel failed — traffic is blocked until you switch it off"
    TunnelState.STOPPING -> "Stopping…"
    TunnelState.FAILED -> lastError ?: "Failed"
}
