package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.Profile

/**
 * What the app needs to read out of wstunnel's log, and the log level it takes to be able to.
 *
 * Kept apart from [WstunnelProcess] because that one needs a device, while every line here is
 * something wstunnel prints and can be checked against plain text.
 */
internal object WstunnelOutput {

    /** The modules whose INFO lines are evaluated below. */
    private const val TLS_TARGET = "wstunnel::protocols::tls::server"
    private const val TUNNEL_IO_TARGET = "wstunnel::tunnel::transport::io"

    private val LEVELS = listOf("off", "error", "warn", "info", "debug", "trace")

    /** The line announcing the local listener. TCP and UDP forwards word it differently. */
    fun readyMarker(proto: Profile.Proto): String = "Starting ${proto.name} server listening"

    /** Whether [TlsLoopDetector] has anything to find, and can tell it apart. */
    fun watchesTls(profile: Profile): Boolean =
        profile.tlsVerify && profile.proto == Profile.Proto.UDP

    /**
     * [userLevel] with INFO switched on for the few modules the app listens to.
     *
     * Without this, `RUST_LOG=warn` suppressed the very line that says the listener is up: every
     * start then ran into the timeout and failed. The user's own setting still decides about
     * everything else, and is left alone entirely where it is already verbose enough.
     */
    fun logFilter(userLevel: String, profile: Profile): String {
        val directives = userLevel.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val needed = buildList {
            add("wstunnel::protocols::${profile.proto.name.lowercase()}::server")
            if (watchesTls(profile)) {
                add(TLS_TARGET)
                add(TUNNEL_IO_TARGET)
            }
        }
        val missing = needed
            .filter { levelFor(it, directives) < LEVELS.indexOf("info") }
            .map { "$it=info" }
        return (directives + missing).joinToString(",")
    }

    /**
     * The level that applies to [target], by the rule of Rust's `EnvFilter`: the directive with
     * the longest matching target wins, and what matches nothing is logged from ERROR up.
     */
    private fun levelFor(target: String, directives: List<String>): Int {
        var bestLength = -1
        var level = LEVELS.indexOf("error")
        for (directive in directives) {
            // `target[span{field}]=level` only applies inside that span, so it promises nothing.
            if ('[' in directive) continue
            val name = directive.substringBefore('=', "").trim()
            val levelName = directive.substringAfter('=').trim().lowercase()
            val parsed = LEVELS.indexOf(levelName).takeIf { it >= 0 }
                ?: levelName.toIntOrNull()?.takeIf { it in LEVELS.indices }

            val (matches, length, value) = when {
                // A bare word is either a level for everything or a target at full verbosity.
                '=' !in directive && parsed != null -> Triple(true, 0, parsed)
                '=' !in directive ->
                    Triple(target.startsWith(directive), directive.length, LEVELS.lastIndex)
                parsed != null -> Triple(target.startsWith(name), name.length, parsed)
                else -> continue
            }
            if (matches && length >= bestLength) {
                bestLength = length
                level = value
            }
        }
        return level
    }
}

/**
 * Notices that wstunnel is stuck in its TLS handshake.
 *
 * With certificate verification on, wstunnel does not report a certificate it cannot verify. It
 * starts the next handshake instead, for ever, and the tunnel looks connected without a single
 * byte getting through. The only trace is one handshake line after another with nothing in
 * between: a handshake that works out is not followed by another until the tunnel it carries has
 * closed, and every other failure prints a line of its own.
 *
 * Only meaningful for a UDP forward, where WireGuard is the one client there is. On a TCP forward
 * every connection starts with a handshake, and a browser opens a handful of them at once.
 */
internal class TlsLoopDetector(
    private val threshold: Int = 4,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private var handshakes = 0
    private var firstAt = 0L

    /** @return true for the one line that makes it a loop */
    fun isStuck(line: String): Boolean {
        val text = AnsiCodes.strip(line)
        when {
            "Doing TLS handshake" in text -> {
                // wstunnel retries within seconds. The same number spread over a day is somebody
                // switching their WireGuard app on and off.
                if (handshakes < threshold && now() - firstAt > WINDOW_MS) handshakes = 0
                if (handshakes == 0) firstAt = now()
                handshakes++
                return handshakes == threshold
            }
            RESETS.any { it in text } -> handshakes = 0
        }
        return false
    }

    companion object {
        private val RESETS = listOf("Closing local", " ERROR ", "Timed out after")

        private const val WINDOW_MS = 30_000L

        const val MESSAGE = "The secure connection to the server keeps failing, most likely " +
            "because its TLS certificate cannot be verified. If the server uses a self-signed " +
            "certificate, turn off \"Verify TLS certificate\" in this profile."
    }
}
