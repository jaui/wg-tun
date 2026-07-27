package com.github.jaui.wgtun.tunnel

/**
 * Phase 1 covers IDLE -> STARTING -> RUNNING and the failure edge. Phase 2 inserts the
 * WireGuard step after RUNNING; phase 4 adds the DEGRADED state with backoff restarts.
 */
enum class TunnelState {
    IDLE,
    STARTING,
    RUNNING,
    STOPPING,
    FAILED,
    ;

    val isBusy: Boolean get() = this == STARTING || this == STOPPING
    val isActive: Boolean get() = this == STARTING || this == RUNNING
}
