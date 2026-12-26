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
     * Whether wstunnel checks the server's certificate, against the CAs this device trusts — see
     * [com.github.jaui.wgtun.tunnel.SystemCertificates].
     *
     * The editor switches it on for new profiles. The default *here* stays off, because it is
     * what a stored or imported profile without the setting was running with, and one of those may
     * talk to a server with a self-signed certificate.
     *
     * Without it, whoever sits between device and server can pose as the server. WireGuard inside
     * the tunnel authenticates and encrypts end to end, so they can neither read nor forge VPN
     * traffic. But they are sent the [pathPrefix], the one thing that keeps strangers off the
     * wstunnel server, and can use the server with it from then on.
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
        //
        // One argument, not two: a random prefix may well start with a dash, and on its own
        // wstunnel would take it for another option and refuse to start.
        if (pathPrefix.isNotBlank()) add("$PATH_PREFIX_FLAG=$pathPrefix")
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
        val prefix = args.indexOf("$PATH_PREFIX_FLAG=$pathPrefix")
        if (prefix >= 0) {
            args[prefix] = "$PATH_PREFIX_FLAG=<path-prefix:${pathPrefix.length} chars>"
        }
        val proxy = args.indexOf("--http-proxy")
        if (proxy >= 0 && proxy + 1 < args.size) {
            args[proxy + 1] = "<http-proxy>"
        }
        // The URL comes last, and may have a user name and password in it.
        args[args.lastIndex] = LogRedactor.withoutUserInfo(serverUrl)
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
        needsTransport && managesWireGuard && proto != Proto.UDP ->
            "WireGuard only speaks UDP. Set the protocol to UDP, or remove the WireGuard config " +
                "to run as transport only."
        needsTransport && managesWireGuard && localBind.trim() !in REACHABLE_ON_LOOPBACK ->
            "WireGuard connects to $LOOPBACK, where nothing listens with this local bind address. " +
                "Use $LOOPBACK."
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

        /** Bind addresses that accept what is sent to [LOOPBACK]. Blank is wstunnel's default. */
        private val REACHABLE_ON_LOOPBACK = setOf("", LOOPBACK, "localhost", "0.0.0.0", "[::]", "::")
    }
}
