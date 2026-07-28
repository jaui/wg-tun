package com.github.jaui.wgtun.tunnel

/**
 * Everything needed to spawn wstunnel in client mode.
 *
 * Mirrors the reference command line:
 * ```
 * libwstunnel.so client \
 *   --http-upgrade-path-prefix <secret> \
 *   -L 'udp://51820:127.0.0.1:51820?timeout_sec=0' \
 *   wss://<host>:443
 * ```
 */
data class WstunnelConfig(
    val serverUrl: String,
    val pathPrefix: String,
    val localPort: Int,
    val remoteHost: String,
    val remotePort: Int,
    val udpTimeoutSec: Int,
    val rustLog: String,
    /**
     * The exported WireGuard `.conf`, verbatim. Blank means transport-only: wstunnel runs and
     * the official WireGuard app drives the tunnel against the local listener.
     *
     * Stored as the original text rather than a parsed model, so the tunnelled variant stays a
     * derived artefact — see [WgConfigTransformer].
     */
    val wgConfig: String = "",
    /**
     * MTU written into the generated WireGuard config. 1280 matches the server side and leaves
     * room for the wstunnel encapsulation; raising it risks UDP fragmentation, which shows up as
     * a collapse in throughput rather than an outright failure.
     */
    val mtu: Int = WgConfigTransformer.TUNNELLED_MTU,
    /** Interface name for the WireGuard tunnel; taken from the imported file name. */
    val tunnelName: String = WgTunnel.DEFAULT_NAME,
) {
    /** Whether this app should bring up its own WireGuard tunnel, or act as transport only. */
    val managesWireGuard: Boolean get() = wgConfig.isNotBlank()

    fun toArguments(): List<String> = buildList {
        add("client")
        // Optional on both sides: wstunnel only enforces a path prefix if the server was
        // started with one. Passing an empty value would send a literal empty prefix and the
        // upgrade would be rejected, so the flag is left out entirely instead.
        if (pathPrefix.isNotBlank()) {
            add(PATH_PREFIX_FLAG)
            add(pathPrefix)
        }
        add("-L")
        add("udp://$localPort:$remoteHost:$remotePort?timeout_sec=$udpTimeoutSec")
        add(serverUrl)
    }

    /**
     * The command line as it goes into the log. The path prefix is the shared secret that
     * authenticates against the server, and logs get copied and pasted into bug reports, so
     * it never appears verbatim.
     */
    fun toRedactedCommandLine(binaryName: String): String {
        val args = toArguments().toMutableList()
        // Redact by position, not by matching the value: a prefix that happens to equal a port
        // or the host would otherwise blank out unrelated arguments and make the log misleading.
        val flag = args.indexOf(PATH_PREFIX_FLAG)
        if (flag >= 0 && flag + 1 < args.size) {
            args[flag + 1] = "<path-prefix:${pathPrefix.length} chars>"
        }
        return (listOf(binaryName) + args).joinToString(" ")
    }

    /** Returns a human readable reason why this config cannot be used, or null if it is fine. */
    fun validationError(): String? = when {
        serverUrl.isBlank() ->
            "Server URL is empty."
        !serverUrl.startsWith("wss://") && !serverUrl.startsWith("ws://") ->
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
        else -> null
    }

    companion object {
        const val PATH_PREFIX_FLAG = "--http-upgrade-path-prefix"

        /**
         * Defaults matching the current Termux setup: wstunnel listens on 51820/udp locally and
         * the server forwards to its own loopback, because it runs with
         * `--restrict-to localhost:51820`. `timeout_sec=0` disables the UDP session timeout,
         * which WireGuard needs since it has no connection teardown.
         */
        val DEFAULT = WstunnelConfig(
            serverUrl = "",
            pathPrefix = "",
            localPort = 51820,
            remoteHost = "127.0.0.1",
            remotePort = 51820,
            udpTimeoutSec = 0,
            rustLog = "info",
        )
    }
}
