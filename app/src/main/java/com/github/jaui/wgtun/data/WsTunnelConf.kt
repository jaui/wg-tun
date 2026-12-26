package com.github.jaui.wgtun.data

import com.github.jaui.wgtun.tunnel.WgTunnel

/**
 * The wstunnel half of a profile, as it travels inside an exported `.conf`.
 *
 * Every field is nullable and means "was not in the block". Absent is therefore distinguishable
 * from "was written with the default value", which is what lets [WsTunnelConf.render] leave
 * defaults out and [applyTo] still not clobber anything.
 */
data class WsTunnelSettings(
    val name: String? = null,
    val serverUrl: String? = null,
    val pathPrefix: String? = null,
    val localBind: String? = null,
    val localPort: Int? = null,
    val remoteHost: String? = null,
    val remotePort: Int? = null,
    val proto: Profile.Proto? = null,
    val udpTimeoutSec: Int? = null,
    val tlsVerify: Boolean? = null,
    val sniOverride: String? = null,
    val httpProxy: String? = null,
    val connectionRetryMaxBackoffSec: Int? = null,
    val websocketPingFrequencySec: Int? = null,
    val rustLog: String? = null,
    val mtu: Int? = null,
    val tunnelEnabled: Boolean? = null,
) {
    /** Overlays whatever the block carried onto [profile], leaving the rest untouched. */
    fun applyTo(profile: Profile): Profile = profile.copy(
        name = name ?: profile.name,
        // Derived rather than carried: one name in the block, one name in the app.
        tunnelName = name?.let(WgTunnel::sanitiseName) ?: profile.tunnelName,
        serverUrl = serverUrl ?: profile.serverUrl,
        pathPrefix = pathPrefix ?: profile.pathPrefix,
        localBind = localBind ?: profile.localBind,
        localPort = localPort ?: profile.localPort,
        remoteHost = remoteHost ?: profile.remoteHost,
        remotePort = remotePort ?: profile.remotePort,
        proto = proto ?: profile.proto,
        udpTimeoutSec = udpTimeoutSec ?: profile.udpTimeoutSec,
        tlsVerify = tlsVerify ?: profile.tlsVerify,
        sniOverride = sniOverride ?: profile.sniOverride,
        httpProxy = httpProxy ?: profile.httpProxy,
        connectionRetryMaxBackoffSec =
            connectionRetryMaxBackoffSec ?: profile.connectionRetryMaxBackoffSec,
        websocketPingFrequencySec = websocketPingFrequencySec ?: profile.websocketPingFrequencySec,
        rustLog = rustLog ?: profile.rustLog,
        mtu = mtu ?: profile.mtu,
        tunnelEnabled = tunnelEnabled ?: profile.tunnelEnabled,
    )

    /**
     * What somebody should know before using a file they were given.
     *
     * These settings do what they say, but they are easily overlooked in the editor and decide who
     * gets to see the connection.
     */
    fun remarks(): List<String> = buildList {
        if (tunnelEnabled != false && serverUrl != null) {
            if (serverUrl.startsWith("ws://", ignoreCase = true)) {
                add("connects without encryption (ws://), so anyone in between can read the path prefix")
            } else if (tlsVerify != true) {
                // An export leaves the line out when it is off, so a missing one says the same.
                add("does not verify the server's TLS certificate")
            }
        }
        if (!localBind.isNullOrBlank() && localBind !in LOOPBACK_NAMES) {
            add("listens on ${shortened(localBind)}, so other devices may be able to use the tunnel")
        }
        if (!httpProxy.isNullOrBlank()) {
            add("connects through the proxy ${shortened(LogRedactor.withoutUserInfo(httpProxy))}")
        }
        if (!remoteHost.isNullOrBlank() && remoteHost !in LOOPBACK_NAMES) {
            add("asks the server to forward to ${shortened(remoteHost)}")
        }
        if (!rustLog.isNullOrBlank() && rustLog != Profile().rustLog) {
            add("sets the log level to ${shortened(rustLog)}")
        }
    }

    /** The file is somebody else's, and nothing limits what it has in these places. */
    private fun shortened(value: String): String =
        if (value.length > MAX_REMARK_VALUE) value.take(MAX_REMARK_VALUE) + "…" else value

    private companion object {
        const val MAX_REMARK_VALUE = 80
        val LOOPBACK_NAMES = setOf(Profile.LOOPBACK, "localhost", "::1", "[::1]")
    }
}

/**
 * Carries the wstunnel settings inside a WireGuard `.conf` as a block of comments.
 *
 * ```
 * # [WSTunnel]
 * # Name = home-vpn
 * # ServerUrl = wss://vpn.example.com:443
 * # PathPrefix = s3cr3t
 *
 * [Interface]
 * ...
 * ```
 *
 * Comments rather than a real `[WSTunnel]` section, and that is not a stylistic choice:
 * [com.wireguard.config.Config.parse] strips everything from `#` onwards, but throws
 * `UNKNOWN_SECTION` on a section it does not know and `UNKNOWN_ATTRIBUTE` on a key it does not
 * know. A real section would make every exported file unreadable for `wg-quick`, for the official
 * app — and for wg-tun itself, which parses with that very class.
 *
 * Parsing is deliberately the opposite of WireGuard's strictness. This block is optional
 * metadata, not a contract: unknown keys are ignored, unparseable numbers fall back to the
 * profile's value, and a missing block is simply no block. A future wg-tun that writes more keys
 * must not make its exports unreadable for an older one.
 */
object WsTunnelConf {

    /** The line that opens the block. Nothing is read before it, so stray comments are safe. */
    const val HEADER = "[WSTunnel]"

    private const val PREFIX = "# "

    private object Key {
        const val NAME = "Name"
        const val SERVER_URL = "ServerUrl"
        const val PATH_PREFIX = "PathPrefix"
        const val LOCAL_BIND = "LocalBind"
        const val LOCAL_PORT = "LocalPort"
        const val REMOTE_HOST = "RemoteHost"
        const val REMOTE_PORT = "RemotePort"
        const val PROTO = "Proto"
        const val UDP_TIMEOUT = "UdpTimeoutSec"
        const val TLS_VERIFY = "TlsVerify"
        const val SNI_OVERRIDE = "SniOverride"
        const val HTTP_PROXY = "HttpProxy"
        const val MAX_BACKOFF = "ConnectionRetryMaxBackoffSec"
        const val PING_FREQUENCY = "WebsocketPingFrequencySec"
        const val RUST_LOG = "RustLog"
        const val MTU = "Mtu"
        const val TUNNEL_ENABLED = "TunnelEnabled"
    }

    /**
     * Renders [profile]'s transport settings as a comment block, terminated by a newline.
     *
     * Fields still at their default are left out. That keeps the block readable and, more to the
     * point, keeps the QR payload small — every byte here competes with the WireGuard config for
     * the same code.
     *
     * @param includeSecrets false leaves out the path prefix and the proxy — the same two values
     *        [Profile.toRedactedCommandLine] hides, for the same reason.
     */
    fun render(profile: Profile, includeSecrets: Boolean = true): String {
        val defaults = Profile()
        val lines = mutableListOf<String>()

        fun put(key: String, value: String) = lines.add("$key = $value")
        fun putIfSet(key: String, value: String, default: String) {
            if (value != default) put(key, value)
        }

        // Always written: this is the profile's identity rather than a setting. Leaving it out
        // when it equals the default would mean an export of a profile named "Default" comes
        // back named after whatever the file happened to be called.
        //
        // The interface name is deliberately not in the block: it is `sanitiseName(Name)`, so
        // carrying it would be a second copy of the same thing that could disagree with the
        // first — plus twenty bytes of QR payload for nothing.
        put(Key.NAME, profile.name)

        putIfSet(Key.SERVER_URL, profile.serverUrl, defaults.serverUrl)
        if (includeSecrets) putIfSet(Key.PATH_PREFIX, profile.pathPrefix, defaults.pathPrefix)
        putIfSet(Key.LOCAL_BIND, profile.localBind, defaults.localBind)
        if (profile.localPort != defaults.localPort) put(Key.LOCAL_PORT, "${profile.localPort}")
        putIfSet(Key.REMOTE_HOST, profile.remoteHost, defaults.remoteHost)
        if (profile.remotePort != defaults.remotePort) put(Key.REMOTE_PORT, "${profile.remotePort}")
        if (profile.proto != defaults.proto) put(Key.PROTO, profile.proto.name)
        if (profile.udpTimeoutSec != defaults.udpTimeoutSec) {
            put(Key.UDP_TIMEOUT, "${profile.udpTimeoutSec}")
        }
        if (profile.tlsVerify != defaults.tlsVerify) put(Key.TLS_VERIFY, "${profile.tlsVerify}")
        putIfSet(Key.SNI_OVERRIDE, profile.sniOverride, defaults.sniOverride)
        if (includeSecrets) putIfSet(Key.HTTP_PROXY, profile.httpProxy, defaults.httpProxy)
        if (profile.connectionRetryMaxBackoffSec != defaults.connectionRetryMaxBackoffSec) {
            put(Key.MAX_BACKOFF, "${profile.connectionRetryMaxBackoffSec}")
        }
        if (profile.websocketPingFrequencySec != defaults.websocketPingFrequencySec) {
            put(Key.PING_FREQUENCY, "${profile.websocketPingFrequencySec}")
        }
        putIfSet(Key.RUST_LOG, profile.rustLog, defaults.rustLog)
        if (profile.mtu != defaults.mtu) put(Key.MTU, "${profile.mtu}")
        if (profile.tunnelEnabled != defaults.tunnelEnabled) {
            put(Key.TUNNEL_ENABLED, "${profile.tunnelEnabled}")
        }

        return (listOf(HEADER) + lines).joinToString("\n") { PREFIX + it } + "\n"
    }

    /**
     * Reads the block out of a `.conf`, or null if there is none.
     *
     * Only comment lines are considered, and only after [HEADER] — a config that merely has
     * `# ServerUrl is not configured` written in it will not be misread as a block.
     */
    fun parse(text: String): WsTunnelSettings? {
        val values = mutableMapOf<String, String>()
        var inBlock = false

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("#")) {
                // Anything that is not a comment ends the block. A blank line does too, so the
                // usual blank line before [Interface] is a terminator rather than a hole.
                if (inBlock) break else continue
            }

            val body = line.removePrefix("#").trim()
            if (!inBlock) {
                if (body.equals(HEADER, ignoreCase = true)) inBlock = true
                continue
            }
            if (body.isEmpty()) break

            val separator = body.indexOf('=')
            // A comment inside the block that is not `key = value` is a note, not a terminator.
            if (separator <= 0) continue
            val key = body.substring(0, separator).trim().lowercase()
            // Split on the *first* `=` only: a path prefix is allowed to contain one.
            values[key] = body.substring(separator + 1).trim()
        }

        if (!inBlock) return null

        fun str(key: String) = values[key.lowercase()]
        fun int(key: String) = str(key)?.toIntOrNull()
        fun bool(key: String) = when (str(key)?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }

        return WsTunnelSettings(
            name = str(Key.NAME)?.takeIf { it.isNotBlank() },
            serverUrl = str(Key.SERVER_URL),
            pathPrefix = str(Key.PATH_PREFIX),
            localBind = str(Key.LOCAL_BIND),
            localPort = int(Key.LOCAL_PORT),
            remoteHost = str(Key.REMOTE_HOST),
            remotePort = int(Key.REMOTE_PORT),
            proto = str(Key.PROTO)?.let { value ->
                Profile.Proto.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
            },
            udpTimeoutSec = int(Key.UDP_TIMEOUT),
            tlsVerify = bool(Key.TLS_VERIFY),
            sniOverride = str(Key.SNI_OVERRIDE),
            httpProxy = str(Key.HTTP_PROXY),
            connectionRetryMaxBackoffSec = int(Key.MAX_BACKOFF),
            websocketPingFrequencySec = int(Key.PING_FREQUENCY),
            rustLog = str(Key.RUST_LOG),
            mtu = int(Key.MTU),
            tunnelEnabled = bool(Key.TUNNEL_ENABLED),
        )
    }

    /**
     * Removes the block, leaving the WireGuard config alone.
     *
     * Used on both ends: on import so the stored `wgConfigOriginal` stays pure WireGuard, and on
     * export so re-exporting an imported profile does not stack two blocks.
     */
    fun strip(text: String): String {
        // Split and rejoin rather than appending newlines: `lines()` treats a trailing newline as
        // a final empty element, and re-appending one to it grows the file on every round trip.
        val kept = mutableListOf<String>()
        var inBlock = false
        var dropped = false

        for (raw in text.lines()) {
            val line = raw.trim()
            val body = if (line.startsWith("#")) line.removePrefix("#").trim() else null

            when {
                inBlock && body != null && body.isNotEmpty() -> continue
                inBlock -> {
                    inBlock = false
                    // The blank line that separated the block from [Interface] goes with it.
                    if (line.isEmpty()) continue
                }
                // Only the first block is removed; a second one is somebody's own comment.
                !dropped && body != null && body.equals(HEADER, ignoreCase = true) -> {
                    inBlock = true
                    dropped = true
                    continue
                }
            }
            kept += raw
        }

        return if (dropped) kept.joinToString("\n") else text
    }
}
