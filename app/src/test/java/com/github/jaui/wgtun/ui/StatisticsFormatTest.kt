package com.github.jaui.wgtun.ui

import com.github.jaui.wgtun.tunnel.PeerStatistics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The strings somebody reads to decide whether their tunnel works, so they are worth pinning
 * down. A unit boundary off by one here is not visible by looking at the screen.
 */
class StatisticsFormatTest {

    private companion object {
        const val NOW = 1_800_000_000_000L

        fun stats(
            rx: Long = 0,
            tx: Long = 0,
            handshakeSecondsAgo: Long? = null,
        ) = PeerStatistics(
            publicKey = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=",
            rxBytes = rx,
            txBytes = tx,
            latestHandshakeEpochMillis =
                handshakeSecondsAgo?.let { NOW - it * 1000 } ?: 0L,
        )
    }

    @Test
    fun `bytes uses binary units, matching wg show`() {
        // Decimal units would put the app at odds with every other tool alongside it.
        assertEquals("0 B", StatisticsFormat.bytes(0))
        assertEquals("512 B", StatisticsFormat.bytes(512))
        assertEquals("1023 B", StatisticsFormat.bytes(1023))
        assertEquals("1.0 KiB", StatisticsFormat.bytes(1024))
        assertEquals("1.0 MiB", StatisticsFormat.bytes(1024L * 1024))
        assertEquals("1.0 GiB", StatisticsFormat.bytes(1024L * 1024 * 1024))
    }

    @Test
    fun `a decimal below ten, none above`() {
        assertEquals("9.4 MiB", StatisticsFormat.bytes((9.4 * 1024 * 1024).toLong()))
        assertEquals("847 MiB", StatisticsFormat.bytes(847L * 1024 * 1024))
    }

    @Test
    fun `the largest unit is not overshot`() {
        // A quantity no phone will produce, but it must not fall off the end of the unit list.
        assertTrue(StatisticsFormat.bytes(Long.MAX_VALUE).endsWith(" TiB"))
    }

    @Test
    fun `transfer names both directions`() {
        assertEquals(
            "↓ 4.0 MiB   ↑ 812 B",
            StatisticsFormat.transfer(stats(rx = 4L * 1024 * 1024, tx = 812)),
        )
    }

    @Test
    fun `handshake age is worded by magnitude`() {
        assertEquals("just now", StatisticsFormat.handshakeAge(stats(handshakeSecondsAgo = 2), NOW))
        assertEquals(
            "42 seconds ago",
            StatisticsFormat.handshakeAge(stats(handshakeSecondsAgo = 42), NOW),
        )
        assertEquals(
            "1 minute ago",
            StatisticsFormat.handshakeAge(stats(handshakeSecondsAgo = 90), NOW),
        )
        assertEquals(
            "7 minutes ago",
            StatisticsFormat.handshakeAge(stats(handshakeSecondsAgo = 450), NOW),
        )
        assertEquals(
            "1 hour ago",
            StatisticsFormat.handshakeAge(stats(handshakeSecondsAgo = 4000), NOW),
        )
        assertEquals(
            "3 hours ago",
            StatisticsFormat.handshakeAge(stats(handshakeSecondsAgo = 11_000), NOW),
        )
    }

    @Test
    fun `a peer that never handshaked has no age`() {
        // The distinction that matters: "never" means nothing ever got through, which is a
        // different problem from a tunnel that has simply been idle.
        assertNull(StatisticsFormat.handshakeAge(stats(), NOW))
        assertFalse(stats().hasHandshaked)
    }

    @Test
    fun `a clock that went backwards does not produce a negative age`() {
        // Handshake times come from the peer's view of the world; NTP can move ours under it.
        assertEquals(
            "just now",
            StatisticsFormat.handshakeAge(stats(handshakeSecondsAgo = -30), NOW),
        )
    }

    @Test
    fun `recency follows the rekey interval`() {
        // WireGuard rekeys about every 120 s and retries quickly; three minutes without one means
        // nothing is getting through, whatever the interface says about being up.
        assertTrue(StatisticsFormat.isRecent(stats(handshakeSecondsAgo = 100), NOW))
        assertFalse(StatisticsFormat.isRecent(stats(handshakeSecondsAgo = 200), NOW))
        assertFalse(StatisticsFormat.isRecent(stats(), NOW))
    }
}
