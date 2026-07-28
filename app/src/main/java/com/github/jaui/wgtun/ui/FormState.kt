package com.github.jaui.wgtun.ui

import com.github.jaui.wgtun.data.ImportedTunnel
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.WgConfigTransformer

/**
 * String-backed mirror of [Profile], so a half-typed number does not have to be a valid Int.
 *
 * Every numeric field falls back to the profile default when it cannot be parsed; the real
 * complaint comes from [Profile.validationError], which the UI shows before starting.
 */
internal data class FormState(
    val id: Long = 0,
    val name: String = "Default",

    val serverUrl: String = "",
    val pathPrefix: String = "",
    val localBind: String = Profile.LOOPBACK,
    val localPort: String = "51820",
    val remoteHost: String = Profile.LOOPBACK,
    val remotePort: String = "51820",
    val proto: Profile.Proto = Profile.Proto.UDP,
    val udpTimeoutSec: String = "0",
    val tlsVerify: Boolean = false,
    val sniOverride: String = "",
    val httpProxy: String = "",
    val connectionRetryMaxBackoffSec: String = "30",
    val websocketPingFrequencySec: String = "30",
    val rustLog: String = "info",

    val wgConfig: String = "",
    val tunnelName: String = "wgtun",
    val mtu: String = WgConfigTransformer.TUNNELLED_MTU.toString(),
    val tunnelEnabled: Boolean = true,
) {
    fun toProfile(): Profile {
        val defaults = Profile()
        return Profile(
            id = id,
            name = name.trim(),
            serverUrl = serverUrl,
            pathPrefix = pathPrefix,
            localBind = localBind,
            localPort = localPort.toIntOrNull() ?: 0,
            remoteHost = remoteHost,
            remotePort = remotePort.toIntOrNull() ?: 0,
            proto = proto,
            udpTimeoutSec = udpTimeoutSec.toIntOrNull() ?: 0,
            tlsVerify = tlsVerify,
            sniOverride = sniOverride,
            httpProxy = httpProxy,
            connectionRetryMaxBackoffSec = connectionRetryMaxBackoffSec.toIntOrNull()
                ?: defaults.connectionRetryMaxBackoffSec,
            websocketPingFrequencySec = websocketPingFrequencySec.toIntOrNull()
                ?: defaults.websocketPingFrequencySec,
            rustLog = rustLog,
            wgConfigOriginal = wgConfig,
            tunnelName = tunnelName,
            mtu = mtu.toIntOrNull() ?: defaults.mtu,
            tunnelEnabled = tunnelEnabled,
        )
    }

    /**
     * Takes over an imported tunnel.
     *
     * Only the host of the original `Endpoint` is used, and only to pre-fill an empty server
     * field. `remoteHost` and `remotePort` are deliberately left alone: the wstunnel server runs
     * with `--restrict-to localhost:51820`, so from its point of view the forwarding target is
     * its own loopback — deriving it from the public address would produce a setting that looks
     * plausible and never works.
     *
     * The port is assumed to be 443 rather than taken from the endpoint, because the endpoint
     * port is WireGuard's UDP port. An existing entry is never overwritten.
     */
    fun applyImported(tunnel: ImportedTunnel): FormState = copy(
        wgConfig = tunnel.originalText,
        tunnelName = tunnel.name,
        // A profile still called "Default" is almost certainly unnamed rather than deliberately
        // named, so the imported tunnel gets to name it.
        name = if (name.isBlank() || name == "Default") tunnel.name else name,
        serverUrl = when {
            serverUrl.isNotBlank() -> serverUrl
            tunnel.endpointHost != null -> "wss://${tunnel.endpointHost}:443"
            else -> serverUrl
        },
    )

    companion object {
        fun from(profile: Profile) = FormState(
            id = profile.id,
            name = profile.name,
            serverUrl = profile.serverUrl,
            pathPrefix = profile.pathPrefix,
            localBind = profile.localBind,
            localPort = profile.localPort.toString(),
            remoteHost = profile.remoteHost,
            remotePort = profile.remotePort.toString(),
            proto = profile.proto,
            udpTimeoutSec = profile.udpTimeoutSec.toString(),
            tlsVerify = profile.tlsVerify,
            sniOverride = profile.sniOverride,
            httpProxy = profile.httpProxy,
            connectionRetryMaxBackoffSec = profile.connectionRetryMaxBackoffSec.toString(),
            websocketPingFrequencySec = profile.websocketPingFrequencySec.toString(),
            rustLog = profile.rustLog,
            wgConfig = profile.wgConfigOriginal,
            tunnelName = profile.tunnelName,
            mtu = profile.mtu.toString(),
            tunnelEnabled = profile.tunnelEnabled,
        )
    }
}

// Test tags, so UI tests can address fields unambiguously -- several of them legitimately hold
// the same text (both ports default to 51820).
internal const val TAG_PROFILE_MENU = "action:profileMenu"
internal const val TAG_PROFILE_NAME = "field:profileName"
internal const val TAG_SERVER_URL = "field:serverUrl"
internal const val TAG_PATH_PREFIX = "field:pathPrefix"
internal const val TAG_LOCAL_PORT = "field:localPort"
internal const val TAG_REMOTE_PORT = "field:remotePort"
internal const val TAG_REMOTE_HOST = "field:remoteHost"
internal const val TAG_WG_CONFIG = "field:wgConfig"
internal const val TAG_WG_CONFIG_REVEAL = "action:revealWgConfig"
internal const val TAG_MTU = "field:mtu"
internal const val TAG_IMPORT = "action:import"
internal const val TAG_TUNNEL_NAME = "label:tunnelName"
internal const val TAG_TLS_VERIFY = "switch:tlsVerify"
internal const val TAG_TUNNEL_ENABLED = "switch:tunnelEnabled"
