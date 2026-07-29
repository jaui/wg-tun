package com.github.jaui.wgtun.tunnel

/**
 * What a running WireGuard interface reports about one peer.
 *
 * The single most useful thing the app can say about a live tunnel, and the reason it exists:
 * without it, "is the tunnel actually carrying anything" can only be answered by comparing public
 * IP addresses with the tunnel on and off, or by reading wstunnel's log and inferring from what
 * it did *not* print. A handshake timestamp answers it outright.
 *
 * Deliberately not `com.wireguard.android.backend.Statistics`: that is keyed by
 * `com.wireguard.crypto.Key` and carries a staleness flag that only means something to the code
 * that polled it. Flattening it here keeps the UI free of the backend's types.
 */
data class PeerStatistics(
    /** Base64, matching what `[Peer] PublicKey` holds, so the UI can pair it with its card. */
    val publicKey: String,
    val rxBytes: Long,
    val txBytes: Long,
    /** 0 when the peer has never completed a handshake. */
    val latestHandshakeEpochMillis: Long,
) {
    val hasHandshaked: Boolean get() = latestHandshakeEpochMillis > 0

    /**
     * Seconds since the last handshake, or null if there has not been one.
     *
     * @param now injected so the formatting can be tested without waiting for a clock.
     */
    fun handshakeAgeSeconds(now: Long = System.currentTimeMillis()): Long? =
        if (hasHandshaked) ((now - latestHandshakeEpochMillis) / 1000).coerceAtLeast(0) else null
}
