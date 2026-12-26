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

    /** Names every connection that fails, on ERROR. */
    private const val CLIENT_TARGET = "wstunnel::tunnel::client::client"

    private val LEVELS = listOf("off", "error", "warn", "info", "debug", "trace")

    /** The line announcing the local listener. TCP and UDP forwards word it differently. */
    fun readyMarker(proto: Profile.Proto): String = "Starting ${proto.name} server listening"

    /** Whether [TlsLoopDetector] has anything to find, and can tell it apart. */
    fun watchesTls(profile: Profile): Boolean =
        profile.tlsVerify && profile.proto == Profile.Proto.UDP

    /** On a TCP forward wstunnel only connects when somebody else does, so nothing can loop. */
    fun watchesRefusals(profile: Profile): Boolean = profile.proto == Profile.Proto.UDP

    /**
     * [userLevel] with enough switched on for the few modules the app listens to.
     *
     * Without this, `RUST_LOG=warn` suppressed the very line that says the listener is up: every
     * start then ran into the timeout and failed. The user's own setting still decides about
     * everything else, and is left alone entirely where it is already verbose enough.
     */
    fun logFilter(userLevel: String, profile: Profile): String {
        val directives = userLevel.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val needed = buildList {
            add("wstunnel::protocols::${profile.proto.name.lowercase()}::server" to "info")
            if (watchesTls(profile)) {
                add(TLS_TARGET to "info")
                add(TUNNEL_IO_TARGET to "info")
            }
            if (watchesRefusals(profile)) add(CLIENT_TARGET to "error")
        }
        val missing = needed
            .filter { (target, level) -> levelFor(target, directives) < LEVELS.indexOf(level) }
            .map { (target, level) -> "$target=$level" }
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

    /** Whether the loop is still going on, as far as the lines so far can tell. */
    val isLooping: Boolean get() = handshakes >= threshold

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

/**
 * Notices that the server answers and turns every connection down.
 *
 * wstunnel's backoff only applies to a server it cannot reach. One that refuses the upgrade, or a
 * proxy in front of it that does, is asked again at once and for ever.
 */
internal class RefusalDetector(
    private val threshold: Int = 5,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private var refusals = 0
    private var firstAt = 0L
    private var status: String? = null

    /** @return what to tell the user, again after every [threshold] refusals in a row, or null */
    fun read(line: String): String? {
        val text = AnsiCodes.strip(line)
        when {
            REFUSED in text -> {
                if (now() - firstAt > WINDOW_MS) refusals = 0
                if (refusals == 0) firstAt = now()
                refusals++
                if (refusals < threshold) return null
                refusals = 0
                return message()
            }
            // On a line of its own below the one it belongs to.
            STATUS in text -> status = text.substringAfter(STATUS).trim().takeWhile { it.isDigit() }
            "Closing local" in text -> refusals = 0
        }
        return null
    }

    private fun message(): String {
        val what = status?.takeIf { it.isNotEmpty() }
            ?.let { "The server refuses the connection (status $it)." }
            ?: "The server drops every connection before it is established."
        return "$what Check the server URL and the path prefix in this profile, they may also " +
            "have been changed on the server."
    }

    private companion object {
        const val REFUSED = "failed to do websocket handshake with the server"
        const val STATUS = "Invalid status code:"
        const val WINDOW_MS = 30_000L
    }
}

/** What a line of wstunnel's output says about the connection as a whole. */
internal sealed interface Trouble {
    /** Something only the user can fix. Reported again for as long as it lasts. */
    data class Problem(val message: String) : Trouble

    /** The last [Problem] is over. */
    data object Over : Trouble

    /** The process keeps hammering a server that says no and has to be stopped. */
    data class Refused(val message: String) : Trouble
}

/** Reads the output of one wstunnel process for [Trouble]. */
internal class TroubleWatch(profile: Profile, now: () -> Long = System::currentTimeMillis) {

    private val tls = TlsLoopDetector(now = now).takeIf { WstunnelOutput.watchesTls(profile) }
    private val refusals =
        RefusalDetector(now = now).takeIf { WstunnelOutput.watchesRefusals(profile) }

    fun read(line: String): Trouble? {
        refusals?.read(line)?.let { return Trouble.Refused(it) }

        val detector = tls ?: return null
        val wasLooping = detector.isLooping
        detector.isStuck(line)
        val text = AnsiCodes.strip(line)
        return when {
            detector.isLooping && "Doing TLS handshake" in text ->
                Trouble.Problem(TlsLoopDetector.MESSAGE)
            // Only a connection that was established can be closed.
            wasLooping && "Closing local" in text -> Trouble.Over
            else -> null
        }
    }
}
