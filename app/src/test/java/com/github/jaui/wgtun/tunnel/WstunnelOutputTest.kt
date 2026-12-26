package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the app reads out of wstunnel's log. The lines are in the format of wstunnel 10.6.2. */
class WstunnelOutputTest {

    private val udp = Profile(serverUrl = "wss://example.test")
    private val tcp = udp.copy(proto = Profile.Proto.TCP)

    // -- the ready line --------------------------------------------------------------------

    @Test
    fun `the listener line is recognised for both protocols`() {
        val udpLine = "INFO wstunnel::protocols::udp::server: Starting UDP server listening cnx " +
            "on 127.0.0.1:51820 with cnx timeout of 0s"
        val tcpLine = "INFO wstunnel::protocols::tcp::server: Starting TCP server listening cnx " +
            "on 127.0.0.1:51820"

        assertTrue(WstunnelOutput.readyMarker(Profile.Proto.UDP) in udpLine)
        // A TCP forward was never recognised, so every start of one ran into the timeout.
        assertTrue(WstunnelOutput.readyMarker(Profile.Proto.TCP) in tcpLine)
        assertFalse(WstunnelOutput.readyMarker(Profile.Proto.TCP) in udpLine)
    }

    // -- the log level that takes ----------------------------------------------------------

    @Test
    fun `a level that already shows the line is left alone`() {
        for (level in listOf("info", "debug", "trace", "INFO", "3", "wstunnel=debug")) {
            assertEquals(level, WstunnelOutput.logFilter(level, udp))
        }
    }

    @Test
    fun `a quieter level gets the one module added that announces the listener`() {
        val added = "wstunnel::protocols::udp::server=info"
        for (level in listOf("warn", "error", "1", "wstunnel=warn", "hyper=debug")) {
            assertEquals("$level,$added", WstunnelOutput.logFilter(level, udp))
        }
        assertEquals(added, WstunnelOutput.logFilter("", udp))
        assertEquals(
            "warn,wstunnel::protocols::tcp::server=info",
            WstunnelOutput.logFilter("warn", tcp),
        )
    }

    @Test
    fun `the most specific directive decides, not the first`() {
        val specific = "warn,wstunnel::protocols::udp=debug"
        assertEquals(specific, WstunnelOutput.logFilter(specific, udp))

        val muted = "info,wstunnel::protocols::udp::server=error"
        assertEquals(
            "$muted,wstunnel::protocols::udp::server=info",
            WstunnelOutput.logFilter(muted, udp),
        )
    }

    @Test
    fun `verification also needs the lines the loop detection reads`() {
        val filter = WstunnelOutput.logFilter("warn", udp.copy(tlsVerify = true))

        assertTrue(filter, "wstunnel::protocols::tls::server=info" in filter)
        assertTrue(filter, "wstunnel::tunnel::transport::io=info" in filter)
    }

    // -- a handshake that never gets anywhere ----------------------------------------------

    private val opening = "INFO wstunnel::protocols::tcp::server: Opening TCP connection to " +
        "example.test:443"
    private val handshake = "INFO wstunnel::protocols::tls::server: Doing TLS handshake using SNI " +
        "DnsName(\"example.test\") with the server example.test:443"

    @Test
    fun `one handshake after the other with nothing in between is a loop, reported once`() {
        val detector = TlsLoopDetector()
        val reports = List(20) { listOf(opening, handshake) }.flatten().count(detector::isStuck)

        assertEquals(1, reports)
    }

    @Test
    fun `a handful of connections over a day is not a loop`() {
        // UDP sessions have no timeout here, so none of them ever reports that it closed.
        var clock = 0L
        val detector = TlsLoopDetector(now = { clock })

        assertFalse((1..20).any { clock += 3_600_000; detector.isStuck(handshake) })
        assertTrue((1..4).any { clock += 2_000; detector.isStuck(handshake) })
    }

    @Test
    fun `a TCP forward is not watched, where many connections at once are normal`() {
        assertTrue(WstunnelOutput.watchesTls(udp.copy(tlsVerify = true)))
        assertFalse(WstunnelOutput.watchesTls(udp))
        assertFalse(WstunnelOutput.watchesTls(tcp.copy(tlsVerify = true)))
    }

    @Test
    fun `colour codes do not hide the loop`() {
        val esc = "\u001B"
        val coloured = "$esc[32m INFO$esc[0m $esc[2mwstunnel::protocols::tls::server$esc[0m: " +
            "Doing TLS$esc[0m handshake using SNI"
        val detector = TlsLoopDetector()

        assertTrue((1..4).any { detector.isStuck(coloured) })
    }

    @Test
    fun `connections that work and end again are not a loop`() {
        val closing = "INFO wstunnel::tunnel::transport::io: Closing local => remote tunnel"
        val detector = TlsLoopDetector()

        assertFalse(List(20) { listOf(opening, handshake, closing) }.flatten().any(detector::isStuck))
    }

    @Test
    fun `an outage that names its own reason is not mistaken for a certificate`() {
        val detector = TlsLoopDetector()
        val reasons = listOf(
            "ERROR wstunnel::tunnel::client: failed to do websocket handshake with the server",
            " ERROR wstunnel::tunnel::client::client: Retrying in 1s, due to error",
            "WARN wstunnel::x: Timed out after 10s doing the TLS handshake",
        )
        // The level is preceded by the timestamp and therefore by a space.
        val lines = List(10) { listOf(opening, handshake, "2026-01-01T00:00:00Z ${reasons[it % 3]}") }

        assertFalse(lines.flatten().any(detector::isStuck))
    }

    @Test
    fun `the message names the switch by its label`() {
        assertTrue("\"Verify TLS certificate\"" in TlsLoopDetector.MESSAGE)
    }

    // -- a server that turns every connection down --------------------------------------------------

    /** As wstunnel 10.6.2 prints it, colours left out. */
    private val refused = listOf(
        "2026-01-01T00:00:00.000000Z  INFO $opening",
        "2026-01-01T00:00:00.000000Z ERROR tunnel{id=\"0\" remote=\"127.0.0.1:51820\"}: " +
            "wstunnel::tunnel::client::client: failed to do websocket handshake with the server " +
            "wss://example.test:443",
        "",
        "Caused by:",
        "    Invalid status code: 400",
    )

    @Test
    fun `being refused over and over is reported, with the reason`() {
        val watch = TroubleWatch(udp, now = { 0 })
        val reports = List(12) { refused }.flatten().mapNotNull(watch::read)

        assertEquals("again for as long as it lasts", 2, reports.size)
        val message = (reports.first() as Trouble.Refused).message
        assertTrue(message, "400" in message && "path prefix" in message)
    }

    @Test
    fun `a refusal now and then is an outage like any other`() {
        var clock = 0L
        val watch = TroubleWatch(udp, now = { clock })
        val reports = List(50) { refused }.flatMap {
            clock += 10_000
            it.mapNotNull(watch::read)
        }
        assertEquals(emptyList<Trouble>(), reports)
    }

    @Test
    fun `the refusals can be read at any log level`() {
        val line = "wstunnel::tunnel::client::client=error"
        assertTrue(line in WstunnelOutput.logFilter("off", udp))
        // Everything else lets errors through by itself.
        listOf("error", "warn", "info").forEach {
            assertFalse(line in WstunnelOutput.logFilter(it, udp))
        }
    }

    // -- when it is over --------------------------------------------------------------------------

    @Test
    fun `a TLS loop is reported for as long as it lasts, and once more when it ends`() {
        val watch = TroubleWatch(udp.copy(tlsVerify = true), now = { 0 })
        val closing = "INFO wstunnel::tunnel::transport::io: Closing local => remote tunnel"

        val reports = (List(6) { handshake } + closing + closing).mapNotNull(watch::read)

        val problem = Trouble.Problem(TlsLoopDetector.MESSAGE)
        assertEquals(listOf(problem, problem, problem, Trouble.Over), reports)
    }
}
