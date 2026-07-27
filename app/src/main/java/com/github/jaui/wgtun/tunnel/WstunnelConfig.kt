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
) {
    fun toArguments(): List<String> = listOf(
        "client",
        PATH_PREFIX_FLAG, pathPrefix,
        "-L", "udp://$localPort:$remoteHost:$remotePort?timeout_sec=$udpTimeoutSec",
        serverUrl,
    )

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
        pathPrefix.isBlank() ->
            "Path prefix is empty."
        localPort !in 1..65535 ->
            "Local port must be between 1 and 65535."
        remoteHost.isBlank() ->
            "Remote host is empty."
        remotePort !in 1..65535 ->
            "Remote port must be between 1 and 65535."
        udpTimeoutSec < 0 ->
            "UDP timeout must be 0 or greater."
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
