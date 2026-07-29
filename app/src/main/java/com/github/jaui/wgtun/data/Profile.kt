package com.github.jaui.wgtun.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.github.jaui.wgtun.tunnel.WgTunnel

/**
 * One saved connection: the wstunnel transport plus the WireGuard config that rides on it.
 *
 * Only one profile can be active at a time, and that is not a policy decision — `GoBackend`
 * tears down a running tunnel before bringing up another, and Android permits a single
 * `VpnService`. Which profile is active is therefore held once, outside this table, rather than
 * as a per-row flag that could contradict itself.
 *
 * [wgConfigOriginal] is stored verbatim. The tunnelled variant is derived on every start, so
 * "direct or through the tunnel" stays a switch ([tunnelEnabled]) instead of a destructive import.
 */
@Entity(tableName = "profiles")
data class Profile(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    val name: String = "Default",

    // -- wstunnel transport ------------------------------------------------------------
    val serverUrl: String = "",
    /** Optional; only needed when the server was started with one. */
    val pathPrefix: String = "",
    /** Bind address of the local listener. Loopback keeps other devices off the tunnel. */
    val localBind: String = LOOPBACK,
    val localPort: Int = 51820,
    /**
     * Forwarding target *as the server sees it*. Not derived from the WireGuard endpoint: the
     * server runs with `--restrict-to localhost:51820`, so from its side this is its own loopback.
     */
    val remoteHost: String = LOOPBACK,
    val remotePort: Int = 51820,
    val proto: Proto = Proto.UDP,
    /** 0 disables the UDP session timeout, which WireGuard needs — it has no teardown. */
    val udpTimeoutSec: Int = 0,
    /**
     * Off by default, matching wstunnel's own default — and verified against a real server:
     * turning it on made wstunnel loop forever on "Doing TLS handshake", never completing the
     * upgrade, while the identical run without it connected on the first attempt.
     *
     * Defensible here in a way it would not be for an ordinary HTTPS client: WireGuard inside
     * the tunnel authenticates and encrypts end to end, so the transport's TLS is not the
     * security boundary. An attacker who intercepts it still cannot read or forge VPN traffic —
     * but they can confirm and disrupt the tunnel, which is why this is worth switching on for
     * servers whose certificate actually validates.
     */
    val tlsVerify: Boolean = false,
    val sniOverride: String = "",
    val httpProxy: String = "",
    /** Caps wstunnel's own exponential reconnect backoff. */
    val connectionRetryMaxBackoffSec: Int = 30,
    /** Keeps middleboxes from dropping an idle websocket. */
    val websocketPingFrequencySec: Int = 30,
    val rustLog: String = "info",

    // -- WireGuard ---------------------------------------------------------------------
    /** The exported `.conf`, verbatim. Blank means transport-only. */
    val wgConfigOriginal: String = "",
    /**
     * The network interface's name, as it appears in Android's VPN settings.
     *
     * **Derived from [name]**, never edited on its own — every write goes through
     * `WgTunnel.sanitiseName(name)`. It used to be a field of its own, and next to the profile
     * name the two were simply read as duplicates. Kept as a column rather than computed on
     * access so the value a tunnel actually ran under stays recorded.
     */
    val tunnelName: String = WgTunnel.DEFAULT_NAME,
    val mtu: Int = WgConfigTransformer.TUNNELLED_MTU,
    /** false runs WireGuard straight at its original endpoint, bypassing wstunnel entirely. */
    val tunnelEnabled: Boolean = true,
) {
    enum class Proto { UDP, TCP }

    /** Whether this app should bring up WireGuard itself, or only provide the transport. */
    val managesWireGuard: Boolean get() = wgConfigOriginal.isNotBlank()

    /** Whether wstunnel is needed at all. A direct profile skips the transport. */
    val needsTransport: Boolean get() = tunnelEnabled

    fun toArguments(): List<String> = buildList {
        add("client")

        // Left out entirely when blank: an empty value would be sent as a literal empty prefix
        // and the upgrade rejected.
        if (pathPrefix.isNotBlank()) {
            add(PATH_PREFIX_FLAG)
            add(pathPrefix)
        }
        // wstunnel does NOT verify certificates unless asked to, so this flag is the difference
        // between an authenticated and a merely encrypted transport.
        if (tlsVerify) add("--tls-verify-certificate")
        if (sniOverride.isNotBlank()) {
            add("--tls-sni-override")
            add(sniOverride)
        }
        if (httpProxy.isNotBlank()) {
            add("--http-proxy")
            add(httpProxy)
        }
        add("--connection-retry-max-backoff")
        add("${connectionRetryMaxBackoffSec}s")
        add("--websocket-ping-frequency")
        add("${websocketPingFrequencySec}s")

        add("-L")
        add(forwardingSpec())
        add(serverUrl)
    }

    /** `{tcp,udp}://[BIND:]PORT:HOST:PORT[?timeout_sec=N]` */
    private fun forwardingSpec(): String {
        val scheme = proto.name.lowercase()
        val bind = if (localBind.isBlank()) "" else "$localBind:"
        // timeout_sec is a UDP-session notion; appending it to a TCP forward is meaningless.
        val timeout = if (proto == Proto.UDP) "?timeout_sec=$udpTimeoutSec" else ""
        return "$scheme://$bind$localPort:$remoteHost:$remotePort$timeout"
    }

    /**
     * The command line as it goes into the log, with the shared secret removed by position.
     * Logs get copied into bug reports.
     */
    fun toRedactedCommandLine(binaryName: String): String {
        val args = toArguments().toMutableList()
        val flag = args.indexOf(PATH_PREFIX_FLAG)
        if (flag >= 0 && flag + 1 < args.size) {
            args[flag + 1] = "<path-prefix:${pathPrefix.length} chars>"
        }
        val proxy = args.indexOf("--http-proxy")
        if (proxy >= 0 && proxy + 1 < args.size) {
            args[proxy + 1] = "<http-proxy>"
        }
        return (listOf(binaryName) + args).joinToString(" ")
    }

    /** A human readable reason why this profile cannot be started, or null if it is fine. */
    fun validationError(): String? = when {
        name.isBlank() ->
            "Profile name is empty."
        tunnelEnabled && serverUrl.isBlank() ->
            "Server URL is empty."
        tunnelEnabled && !serverUrl.startsWith("wss://") && !serverUrl.startsWith("ws://") ->
            "Server URL must start with wss:// or ws://."
        localPort !in 1..65535 ->
            "Local port must be between 1 and 65535."
        remoteHost.isBlank() ->
            "Remote host is empty."
        remotePort !in 1..65535 ->
            "Remote port must be between 1 and 65535."
        udpTimeoutSec < 0 ->
            "UDP timeout must be 0 or greater."
        mtu !in 576..1500 ->
            "MTU must be between 576 and 1500."
        connectionRetryMaxBackoffSec !in 1..3600 ->
            "Reconnect backoff must be between 1 and 3600 seconds."
        websocketPingFrequencySec !in 1..3600 ->
            "Websocket ping frequency must be between 1 and 3600 seconds."
        !tunnelEnabled && !managesWireGuard ->
            "A direct profile has nothing to do without a WireGuard config."
        else -> null
    }

    companion object {
        const val PATH_PREFIX_FLAG = "--http-upgrade-path-prefix"
        const val LOOPBACK = "127.0.0.1"
    }
}
