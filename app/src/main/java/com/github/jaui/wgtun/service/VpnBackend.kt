package com.github.jaui.wgtun.service

import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeoutException

/**
 * What [GoBackendWireGuard] needs of `GoBackend`, and nothing else.
 *
 * `GoBackend` is a final class around a native library and a service. How this app deals with the
 * moments in which that service comes and goes can only be tested without the real one.
 */
internal interface VpnBackend {

    /** Blocks, and starts the VPN service if there is none. */
    fun setState(tunnel: Tunnel, state: Tunnel.State, config: Config?)

    fun isUp(tunnel: Tunnel): Boolean

    /**
     * Whether the VPN service exists at the moment.
     *
     * `GoBackend` stops it along with a tunnel, but Android ends it when it gets to it. Until
     * then the service takes down whatever `GoBackend` has up, including the next tunnel.
     */
    fun isServiceRunning(): Boolean

    /** Returns once the main thread, where services end, has done what it was busy with. */
    suspend fun awaitMainThread()

    /** Looks the host up, which can block for a long time. The result stays in [endpoint]. */
    suspend fun resolve(endpoint: InetEndpoint): Boolean

    fun statistics(tunnel: Tunnel): List<PeerStatistics>
}

/**
 * @param backend deferred, because constructing a `GoBackend` loads the wireguard-go native
 *   library — a cost a profile that never brings WireGuard up should not pay.
 */
internal class GoVpnBackend(private val backend: () -> GoBackend) : VpnBackend {

    override fun setState(tunnel: Tunnel, state: Tunnel.State, config: Config?) {
        backend().setState(tunnel, state, config)
    }

    override fun isUp(tunnel: Tunnel): Boolean = backend().getState(tunnel) == Tunnel.State.UP

    /** Asks for something only a running service can answer. There is no more direct way. */
    override fun isServiceRunning(): Boolean = try {
        backend().isAlwaysOn
        true
    } catch (_: TimeoutException) {
        false
    } catch (_: LinkageError) {
        // Android before 10 does not know the question, but there was somebody to put it to.
        true
    }

    override suspend fun awaitMainThread() = withContext(Dispatchers.Main) {}

    /**
     * Not a child of the caller, because a lookup cannot be interrupted: a tunnel that is stopped
     * would have to wait until the system gives up on its name servers.
     */
    override suspend fun resolve(endpoint: InetEndpoint): Boolean =
        CoroutineScope(Dispatchers.IO).async { endpoint.resolved.isPresent }.await()

    /**
     * `Statistics` is keyed by `com.wireguard.crypto.Key`; the UI has the peer's public key as
     * the base64 string from the config, so the mapping happens here rather than forcing that
     * type across the boundary.
     */
    override fun statistics(tunnel: Tunnel): List<PeerStatistics> {
        val stats = backend().getStatistics(tunnel)
        return stats.peers().mapNotNull { key ->
            val peer = stats.peer(key) ?: return@mapNotNull null
            PeerStatistics(
                publicKey = key.toBase64(),
                rxBytes = peer.rxBytes(),
                txBytes = peer.txBytes(),
                latestHandshakeEpochMillis = peer.latestHandshakeEpochMillis(),
            )
        }
    }
}
