package com.github.jaui.wgtun.tunnel

/**
 * Follows the state machine from the plan: `IDLE -> WS_CONNECTING -> WS_UP -> WG_UP`.
 *
 * [WS_UP] is a legitimate resting state, not just a step on the way to [WG_UP]: without a
 * WireGuard config the app is a pure transport and the official WireGuard app drives the
 * tunnel, which is exactly what phase 1 delivered. Phase 4 adds DEGRADED with backoff restarts.
 */
enum class TunnelState {
    IDLE,

    /** wstunnel is starting; its local UDP listener has not reported in yet. */
    STARTING,

    /** Transport is up. No WireGuard tunnel of our own — point the official app at it. */
    WS_UP,

    /** Transport is up and carrying our own WireGuard tunnel. */
    WG_UP,

    /**
     * The wstunnel process died without being asked to. The tunnel is meant to be up, so a
     * restart is pending with backoff. WireGuard is deliberately left running: its endpoint is
     * loopback, so it simply resumes once the transport returns, and tearing the VPN down would
     * drop every connection over a hiccup that usually lasts a second.
     */
    DEGRADED,

    STOPPING,
    FAILED,
    ;

    val isBusy: Boolean get() = this == STARTING || this == STOPPING
    val isActive: Boolean
        get() = this == STARTING || this == WS_UP || this == WG_UP || this == DEGRADED
}
