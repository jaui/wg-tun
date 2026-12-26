package com.github.jaui.wgtun.tunnel

/**
 * The way up is `IDLE -> STARTING -> WS_UP -> WG_UP -> CONNECTED`.
 *
 * [WS_UP] is a legitimate resting state, not just a step on the way to [WG_UP]: without a
 * WireGuard config the app is a pure transport and the official WireGuard app drives the
 * tunnel. Both arrangements are supported.
 */
enum class TunnelState {
    IDLE,

    /** wstunnel is starting; its local UDP listener has not reported in yet. */
    STARTING,

    /** Transport is up. No WireGuard tunnel of our own — point the official app at it. */
    WS_UP,

    /**
     * Our own WireGuard interface is up and holds the traffic, but nobody has answered on it yet
     * — or not any more. Android would call this connected, and nothing gets through.
     */
    WG_UP,

    /** The server has answered through the tunnel. The only state to be called "connected". */
    CONNECTED,

    /**
     * The wstunnel process died without being asked to, or was stopped because the server turned
     * every connection down. The tunnel is meant to be up, so a restart is pending with backoff.
     * WireGuard is deliberately left running: its endpoint is loopback, so it simply resumes once
     * the transport returns, and tearing the VPN down would drop every connection over a hiccup
     * that usually lasts a second.
     */
    DEGRADED,

    /**
     * The tunnel failed for good, and the user asked for its traffic to be held back in that
     * case. An interface without a server behind it swallows everything the tunnel would have
     * carried, until the tunnel is switched off.
     */
    BLOCKED,

    STOPPING,
    FAILED,
    ;

    val isBusy: Boolean get() = this == STARTING || this == STOPPING

    /** Something is up and has to be switched off, which includes a block. */
    val isActive: Boolean
        get() = this == STARTING || this == WS_UP || this == WG_UP || this == CONNECTED ||
            this == DEGRADED || this == BLOCKED
}
