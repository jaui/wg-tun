package com.github.jaui.wgtun.ui

import com.github.jaui.wgtun.tunnel.PeerStatistics
import java.util.Locale

/**
 * Turning counters into the two sentences the detail screen shows.
 *
 * Kept out of the composable so it can be tested on the JVM without a Compose rule — these are
 * the strings somebody reads to decide whether their tunnel is working, and an off-by-one in a
 * unit boundary is exactly the kind of thing nobody notices by looking.
 */
internal object StatisticsFormat {

    /**
     * Binary units, matching what `wg show` and the official app report.
     *
     * Decimal units would make the app disagree with every other tool the same person is likely
     * to have open next to it.
     */
    fun bytes(value: Long): String {
        if (value < 1024) return "$value B"
        val units = listOf("KiB", "MiB", "GiB", "TiB")
        var size = value.toDouble() / 1024
        var unit = 0
        while (size >= 1024 && unit < units.lastIndex) {
            size /= 1024
            unit++
        }
        // One decimal below 10, none above: "9.4 MiB" is useful, "847.3 MiB" is noise.
        //
        // Locale.ROOT, not the device's: the rest of this screen is English, and `wg show` prints
        // a dot. A German phone would otherwise render "9,4 MiB" in the middle of English labels
        // — and the test for it would pass or fail depending on the machine it ran on.
        return if (size < 10) String.format(Locale.ROOT, "%.1f %s", size, units[unit])
        else String.format(Locale.ROOT, "%.0f %s", size, units[unit])
    }

    /** `"↓ 4.2 MiB  ↑ 812 KiB"` */
    fun transfer(stats: PeerStatistics): String =
        "↓ ${bytes(stats.rxBytes)}   ↑ ${bytes(stats.txBytes)}"

    /**
     * How long ago the last handshake was, or null when there has never been one.
     *
     * WireGuard rekeys about every two minutes, so anything past a few minutes means the peer has
     * gone quiet — the wording gets vaguer as the number stops being reassuring.
     */
    fun handshakeAge(stats: PeerStatistics, now: Long = System.currentTimeMillis()): String? {
        val seconds = stats.handshakeAgeSeconds(now) ?: return null
        return when {
            seconds < 5 -> "just now"
            seconds < 60 -> "$seconds seconds ago"
            seconds < 120 -> "1 minute ago"
            seconds < 3600 -> "${seconds / 60} minutes ago"
            seconds < 7200 -> "1 hour ago"
            else -> "${seconds / 3600} hours ago"
        }
    }

    /**
     * Whether the handshake is recent enough to call the peer live.
     *
     * The rekey interval is 120 s and a retry follows quickly; three minutes without one means
     * nothing is getting through, whatever the interface claims about being up.
     */
    fun isRecent(stats: PeerStatistics, now: Long = System.currentTimeMillis()): Boolean =
        (stats.handshakeAgeSeconds(now) ?: Long.MAX_VALUE) < STALE_AFTER_SECONDS

    const val STALE_AFTER_SECONDS = 180L
}
