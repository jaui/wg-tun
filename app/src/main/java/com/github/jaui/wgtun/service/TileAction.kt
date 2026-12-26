package com.github.jaui.wgtun.service

import com.github.jaui.wgtun.tunnel.TunnelState

/** What a tap on the quick-settings tile leads to. */
internal enum class TileAction {
    NONE,
    STOP,

    /** Stops the tunnel, but only after the device has been unlocked. */
    UNLOCK_THEN_STOP,
    START,

    /** Something is needed that only the app itself can ask for. */
    OPEN_APP,
    ;

    companion object {
        /**
         * @param managesWireGuard whether the profile about to start brings up a VPN of its own,
         *        or null if there is no profile at all
         * @param isLocked whether the device is locked with something only its owner has
         * @param hasVpnConsent deliberately a function, called only when the answer is needed:
         *        `VpnService.prepare` does not just ask. If consent was given earlier it takes
         *        the VPN slot on the spot, which disconnects whichever app is using it — for a
         *        transport-only profile that is the very WireGuard app it is meant to serve.
         */
        fun of(
            state: TunnelState,
            managesWireGuard: Boolean?,
            isLocked: Boolean,
            hasVpnConsent: () -> Boolean,
        ): TileAction = when {
            state.isBusy -> NONE
            // Only switching *off* asks for the owner. Switching on protects the traffic, and
            // whoever holds the phone gains nothing by it.
            state.isActive -> if (isLocked) UNLOCK_THEN_STOP else STOP
            managesWireGuard == null -> OPEN_APP
            managesWireGuard && !hasVpnConsent() -> OPEN_APP
            else -> START
        }
    }
}
