package com.github.jaui.wgtun.service

import android.util.Log
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.github.jaui.wgtun.tunnel.TunnelException
import com.github.jaui.wgtun.tunnel.UnusableConfigException
import com.github.jaui.wgtun.tunnel.VpnLostException
import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.github.jaui.wgtun.tunnel.WgTunnel
import com.github.jaui.wgtun.tunnel.WireGuard
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * Adapts `GoBackend` to the orchestrator's [WireGuard].
 *
 * Turning `BackendException.Reason` into a sentence belongs here rather than in the orchestrator:
 * the reasons are a wireguard-android detail, and the orchestrator should not have to grow an
 * import to say "another VPN may be active".
 */
internal class GoBackendWireGuard(
    private val ownPackage: String,
    private val backend: VpnBackend,
) : WireGuard {

    private companion object {
        const val TAG = "GoBackendWireGuard"

        /** For the VPN service to end. Only a main thread that is stuck takes that long. */
        const val SERVICE_END_TIMEOUT_MS = 5_000L
        const val SERVICE_POLL_MS = 25L

        /** For finding the server's address, and the pause between two attempts. */
        const val RESOLVE_TIMEOUT_MS = 20_000L
        const val RESOLVE_RETRY_MS = 1_000L

        const val LOST_WHILE_STARTING = "Android ended the VPN connection while it was being set " +
            "up - another VPN app may have taken over."
        const val LOST_WITH_OLD_SERVICE = "The VPN ended together with the previous one, which " +
            "takes too long to go away. Try again."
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
        } catch (e: UnusableConfigException) {
            throw TunnelException(e.message)
        } catch (e: Exception) {
            throw TunnelException(
                "The WireGuard config could not be parsed: ${WgConfigTransformer.describe(e)}"
            )
        }

        if (profile.tunnelEnabled) {
            LogBuffer.appendInternal(
                "bringing WireGuard up: endpoint -> ${WgConfigTransformer.LOOPBACK}:" +
                    "${profile.localPort}, MTU ${profile.mtu}, excluding $ownPackage"
            )
        }

        resolveEndpoints(config)
        establish(profile, config, onDown)
    }

    override suspend fun block(profile: Profile, onDown: () -> Unit): Unit = withContext(Dispatchers.IO) {
        val config = try {
            WgConfigTransformer.blocking(profile.wgConfigOriginal, ownPackage, profile.mtu)
        } catch (e: Exception) {
            throw TunnelException(WgConfigTransformer.describe(e))
        }
        // Not left to setState, which would put the new interface up right behind the old one.
        down()
        establish(profile, config, onDown)
    }

    /**
     * Finds the servers' addresses before `GoBackend` does.
     *
     * It would do so by itself, but in a way nothing can interrupt: up to ten attempts with a
     * second in between, during which the tunnel cannot be stopped. What is found here is kept in
     * the endpoint, so it has nothing left to look up.
     */
    private suspend fun resolveEndpoints(config: Config) {
        for (endpoint in config.peers.mapNotNull { it.endpoint.orElse(null) }) {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                while (!backend.resolve(endpoint)) delay(RESOLVE_RETRY_MS)
            } ?: throw TunnelException(
                "The address of the server ${endpoint.host.take(100)} could not be found. Check " +
                    "the network connection."
            )
        }
    }

    /**
     * Puts the interface up and makes sure that it still is.
     *
     * `GoBackend` reports a tunnel as up even if its service ended in the middle of that, and
     * then nobody ever hears that there is no VPN. If the service of an earlier tunnel was still
     * around, that one is to blame and a second attempt is fine. Otherwise somebody took the VPN
     * away on purpose, and it is not ours to take back.
     *
     * @throws VpnLostException in that second case
     */
    private suspend fun establish(profile: Profile, config: Config, onDown: () -> Unit) {
        repeat(2) { attempt ->
            val oldServiceRunning = backend.isServiceRunning()
            if (tryEstablish(profile, config, onDown)) return
            if (!oldServiceRunning) throw VpnLostException(LOST_WHILE_STARTING)
            if (attempt == 0) {
                LogBuffer.appendInternal("the VPN ended together with the previous one, trying again")
            }
        }
        throw TunnelException(LOST_WITH_OLD_SERVICE)
    }

    private enum class Phase { STARTING, UP, LOST }

    /** @return false if the interface is already gone again */
    private suspend fun tryEstablish(profile: Profile, config: Config, onDown: () -> Unit): Boolean {
        val phase = AtomicReference(Phase.STARTING)
        val started = WgTunnel(WgTunnel.sanitiseName(profile.tunnelName)) {
            if (!phase.compareAndSet(Phase.STARTING, Phase.LOST)) onDown()
        }
        tunnel = started
        try {
            backend.setState(started, Tunnel.State.UP, config)
        } catch (e: BackendException) {
            // Android's builder refuses with an exception of its own. It returns nothing, which is
            // what this reason stands for, only to an app that does not have the VPN any more.
            if (e.reason == BackendException.Reason.TUN_CREATION_ERROR) {
                throw VpnLostException(LOST_WHILE_STARTING)
            }
            throw TunnelException(describe(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TunnelException("WireGuard failed to start: ${e.message?.take(200)}")
        }

        // A service that is ending does so on the main thread, in one go. After this it either
        // has or it has not begun, and from then on it reports the tunnel it takes down.
        backend.awaitMainThread()
        if (backend.isUp(started) && backend.isServiceRunning() &&
            phase.compareAndSet(Phase.STARTING, Phase.UP)
        ) return true
        down()
        return false
    }

    override suspend fun down(): Unit = withContext(Dispatchers.IO) {
        val wasUp = tunnel.state.value == Tunnel.State.UP
        tunnel.expectDown()
        runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
            .onFailure { Log.w(TAG, "could not bring WireGuard down", it) }
        if (wasUp) awaitServiceEnd()
    }

    /**
     * `GoBackend` stops its service without waiting for it, and has nothing that says when it is
     * gone. An interface established before that is destroyed along with it.
     */
    private suspend fun awaitServiceEnd() {
        withTimeoutOrNull(SERVICE_END_TIMEOUT_MS) {
            while (backend.isServiceRunning()) delay(SERVICE_POLL_MS)
        } ?: LogBuffer.appendInternal("the VPN service is taking its time to end")
    }

    override suspend fun statistics(): List<PeerStatistics> = withContext(Dispatchers.IO) {
        runCatching { backend.statistics(tunnel) }.getOrDefault(emptyList())
    }

    private fun describe(e: BackendException): String = when (e.reason) {
        BackendException.Reason.VPN_NOT_AUTHORIZED ->
            "VPN permission was not granted. Open the app and confirm the system dialog."
        BackendException.Reason.UNABLE_TO_START_VPN ->
            "Android did not start the VPN service in time."
        else -> "WireGuard failed to start (${e.reason})."
    }
}
