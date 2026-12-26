package com.github.jaui.wgtun.service

import android.util.Log
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.github.jaui.wgtun.tunnel.TunnelException
import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.github.jaui.wgtun.tunnel.WgTunnel
import com.github.jaui.wgtun.tunnel.WireGuard
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Adapts `GoBackend` to the orchestrator's [WireGuard].
 *
 * Turning `BackendException.Reason` into a sentence belongs here rather than in the orchestrator:
 * the reasons are a wireguard-android detail, and the orchestrator should not have to grow an
 * import to say "another VPN may be active".
 *
 * @param backend deferred, because constructing a `GoBackend` loads the wireguard-go native
 *   library — a cost a profile that never brings WireGuard up should not pay.
 */
internal class GoBackendWireGuard(
    private val ownPackage: String,
    private val backend: () -> GoBackend,
) : WireGuard {

    private companion object {
        const val TAG = "GoBackendWireGuard"

        /**
         * How long to leave alone after a tunnel has come down.
         *
         * `GoBackend` stops its `VpnService` without waiting for it. An interface established
         * before that service is really gone is destroyed along with it.
         */
        const val SERVICE_SETTLE_MS = 500L
    }

    /** Recreated per start, so each profile keeps its own interface name. */
    private var tunnel = WgTunnel()

    override suspend fun up(profile: Profile, onDown: () -> Unit): Unit = withContext(Dispatchers.IO) {
        val config = try {
            if (profile.tunnelEnabled) {
                WgConfigTransformer.tunnelled(
                    original = profile.wgConfigOriginal,
                    localPort = profile.localPort,
                    ownPackage = ownPackage,
                    mtu = profile.mtu,
                )
            } else {
                // Direct: the original config verbatim, endpoint and all. Nothing to rewrite,
                // because there is no local listener to point at and no loop to break.
                WgConfigTransformer.verbatim(profile.wgConfigOriginal)
            }
        } catch (e: BadConfigException) {
            throw TunnelException(
                "The WireGuard config could not be parsed: ${WgConfigTransformer.describe(e)}"
            )
        } catch (e: IllegalArgumentException) {
            throw TunnelException(e.message ?: "The WireGuard config cannot be tunnelled.")
        }

        if (profile.tunnelEnabled) {
            LogBuffer.appendInternal(
                "bringing WireGuard up: endpoint -> ${WgConfigTransformer.LOOPBACK}:" +
                    "${profile.localPort}, MTU ${profile.mtu}, excluding $ownPackage"
            )
        }

        establish(profile, config, onDown)
    }

    override suspend fun block(profile: Profile, onDown: () -> Unit): Unit = withContext(Dispatchers.IO) {
        val config = WgConfigTransformer.blocking(profile.wgConfigOriginal, ownPackage, profile.mtu)
        // Not left to setState, which would put the new interface up right behind the old one.
        down()
        establish(profile, config, onDown)
    }

    private fun establish(profile: Profile, config: Config, onDown: () -> Unit) {
        try {
            tunnel = WgTunnel(WgTunnel.sanitiseName(profile.tunnelName), onDown)
            backend().setState(tunnel, Tunnel.State.UP, config)
        } catch (e: BackendException) {
            throw TunnelException(describe(e))
        } catch (e: Exception) {
            throw TunnelException("WireGuard failed to start: ${e.message}")
        }
    }

    override suspend fun down(): Unit = withContext(Dispatchers.IO) {
        val wasUp = tunnel.state.value == Tunnel.State.UP
        tunnel.expectDown()
        runCatching { backend().setState(tunnel, Tunnel.State.DOWN, null) }
            .onFailure { Log.w(TAG, "could not bring WireGuard down", it) }
        if (wasUp) delay(SERVICE_SETTLE_MS)
    }

    /**
     * Reads the counters wireguard-go keeps, flattened away from the backend's own types.
     *
     * `Statistics` is keyed by `com.wireguard.crypto.Key`; the UI has the peer's public key as
     * the base64 string from the config, so the mapping happens here rather than forcing that
     * type across the boundary.
     */
    override suspend fun statistics(): List<PeerStatistics> = withContext(Dispatchers.IO) {
        val stats = runCatching { backend().getStatistics(tunnel) }.getOrNull()
            ?: return@withContext emptyList()

        stats.peers().mapNotNull { key ->
            val peer = stats.peer(key) ?: return@mapNotNull null
            PeerStatistics(
                publicKey = key.toBase64(),
                rxBytes = peer.rxBytes(),
                txBytes = peer.txBytes(),
                latestHandshakeEpochMillis = peer.latestHandshakeEpochMillis(),
            )
        }
    }

    private fun describe(e: BackendException): String = when (e.reason) {
        BackendException.Reason.VPN_NOT_AUTHORIZED ->
            "VPN permission was not granted. Open the app and confirm the system dialog."
        BackendException.Reason.UNABLE_TO_START_VPN ->
            "Android did not start the VPN service in time."
        BackendException.Reason.TUN_CREATION_ERROR ->
            "The TUN interface could not be created. Another VPN may be active."
        else -> "WireGuard failed to start (${e.reason})."
    }
}
