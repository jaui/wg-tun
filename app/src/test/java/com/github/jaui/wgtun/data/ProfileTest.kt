package com.github.jaui.wgtun.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wstunnel command line, built from a profile.
 *
 * This is the one place where a mistake is invisible until a connection silently fails: a
 * misplaced argument, a flag passed empty, or a secret left unredacted in the log all look fine
 * in the UI. Each test therefore pins one concrete property of the produced argument list rather
 * than comparing the whole thing, so a deliberate addition does not fail everything at once.
 */
class ProfileTest {

    private val valid = Profile(
        name = "Home",
        serverUrl = "wss://example.org:443",
        pathPrefix = "s3cret-prefix",
        localPort = 51820,
        remoteHost = "127.0.0.1",
        remotePort = 51820,
        udpTimeoutSec = 0,
        rustLog = "info",
    )

    private fun List<String>.valueOf(flag: String): String? {
        val i = indexOf(flag)
        return if (i >= 0 && i + 1 < size) this[i + 1] else null
    }

    @Test
    fun `the forwarding spec keeps local and remote apart`() {
        val spec = valid.copy(localPort = 51821, remotePort = 51820).toArguments().valueOf("-L")

        assertEquals("udp://127.0.0.1:51821:127.0.0.1:51820?timeout_sec=0", spec)
    }

    @Test
    fun `a blank local bind leaves the bind out of the spec`() {
        val spec = valid.copy(localBind = "").toArguments().valueOf("-L")

        assertEquals("udp://51820:127.0.0.1:51820?timeout_sec=0", spec)
    }

    @Test
    fun `tcp forwarding carries no udp timeout`() {
        // timeout_sec is a UDP-session notion; on a TCP forward it means nothing.
        val spec = valid.copy(proto = Profile.Proto.TCP).toArguments().valueOf("-L")

        assertEquals("tcp://127.0.0.1:51820:127.0.0.1:51820", spec)
    }

    @Test
    fun `the server url comes last`() {
        assertEquals("wss://example.org:443", valid.toArguments().last())
    }

    @Test
    fun `a blank path prefix drops the flag entirely`() {
        // An empty value would be sent as a literal empty prefix and the upgrade rejected.
        val args = valid.copy(pathPrefix = "").toArguments()

        assertTrue(args.none { it.startsWith(Profile.PATH_PREFIX_FLAG) })
    }

    @Test
    fun `certificate verification is opt-in and off unless asked for`() {
        // The editor asks for it in new profiles. Everything stored or imported without the
        // setting was running without the check, and may depend on that.
        assertFalse(Profile().toArguments().contains("--tls-verify-certificate"))
        assertTrue(valid.copy(tlsVerify = true).toArguments().contains("--tls-verify-certificate"))
    }

    @Test
    fun `resilience flags are always passed`() {
        val args = valid.copy(
            connectionRetryMaxBackoffSec = 45,
            websocketPingFrequencySec = 20,
        ).toArguments()

        assertEquals("45s", args.valueOf("--connection-retry-max-backoff"))
        assertEquals("20s", args.valueOf("--websocket-ping-frequency"))
    }

    @Test
    fun `optional transport settings only appear when set`() {
        val bare = valid.toArguments()
        assertFalse(bare.contains("--tls-sni-override"))
        assertFalse(bare.contains("--http-proxy"))

        val full = valid.copy(sniOverride = "cdn.example", httpProxy = "u:p@proxy:8080").toArguments()
        assertEquals("cdn.example", full.valueOf("--tls-sni-override"))
        assertEquals("u:p@proxy:8080", full.valueOf("--http-proxy"))
    }

    @Test
    fun `redaction is positional and hides both secrets`() {
        val redacted = valid.copy(httpProxy = "user:pw@proxy:8080")
            .toRedactedCommandLine("libwstunnel.so")

        assertFalse("path prefix leaked", redacted.contains("s3cret-prefix"))
        assertFalse("proxy credentials leaked", redacted.contains("user:pw"))
        assertTrue(redacted.contains("<path-prefix:13 chars>"))
        assertTrue(redacted.contains("<http-proxy>"))
        // The rest must stay readable or the log is useless for debugging.
        assertTrue(redacted.contains("wss://example.org:443"))
    }

    @Test
    fun `redaction does not touch a colliding value elsewhere`() {
        val collides = valid.copy(pathPrefix = "51820")
        val redacted = collides.toRedactedCommandLine("libwstunnel.so")

        assertTrue(redacted.contains("<path-prefix:5 chars>"))
        assertTrue(
            "the forwarding spec must survive redaction",
            redacted.contains("udp://127.0.0.1:51820:127.0.0.1:51820?timeout_sec=0"),
        )
    }

    @Test
    fun `a complete profile validates`() {
        assertNull(valid.validationError())
    }

    @Test
    fun `incomplete or malformed profiles are rejected`() {
        assertNotNull(valid.copy(name = " ").validationError())
        assertNotNull(valid.copy(serverUrl = "").validationError())
        assertNotNull(valid.copy(serverUrl = "https://example.org").validationError())
        assertNotNull(valid.copy(localPort = 0).validationError())
        assertNotNull(valid.copy(localPort = 70000).validationError())
        assertNotNull(valid.copy(remoteHost = "").validationError())
        assertNotNull(valid.copy(remotePort = -1).validationError())
        assertNotNull(valid.copy(udpTimeoutSec = -1).validationError())
        assertNotNull(valid.copy(mtu = 100).validationError())
        assertNotNull(valid.copy(connectionRetryMaxBackoffSec = 0).validationError())
        assertNotNull(valid.copy(websocketPingFrequencySec = 0).validationError())
    }

    @Test
    fun `a direct profile needs no server url but does need a config`() {
        val direct = valid.copy(tunnelEnabled = false, serverUrl = "")

        assertNotNull("nothing to do without a config", direct.validationError())
        assertNull(direct.copy(wgConfigOriginal = "[Interface]").validationError())
    }

    @Test
    fun `a direct profile does not need the transport`() {
        assertTrue(valid.needsTransport)
        assertFalse(valid.copy(tunnelEnabled = false).needsTransport)
    }

    @Test
    fun `plain ws is allowed alongside wss`() {
        assertNull(valid.copy(serverUrl = "ws://example.org:80").validationError())
    }

    @Test
    fun `defaults describe the existing termux setup`() {
        val defaults = Profile()

        assertEquals(51820, defaults.localPort)
        assertEquals(51820, defaults.remotePort)
        // The server runs with --restrict-to localhost:51820, so from its point of view the
        // destination is its own loopback -- not the public address from the WireGuard config.
        assertEquals("127.0.0.1", defaults.remoteHost)
        // WireGuard has no connection teardown, so the UDP session must not time out.
        assertEquals(0, defaults.udpTimeoutSec)
        assertFalse("matches wstunnel's own default and what actually connects", defaults.tlsVerify)
    }

    // -- settings WireGuard cannot work with ------------------------------------------------------

    private val managed = Profile(
        name = "home",
        serverUrl = "wss://example.test",
        wgConfigOriginal = "[Interface]\n[Peer]\n",
    )

    @Test
    fun `WireGuard over a TCP forward is refused, a TCP forward on its own is not`() {
        val tcp = managed.copy(proto = Profile.Proto.TCP)

        assertTrue(tcp.validationError()!!.contains("only speaks UDP"))
        assertNull(tcp.copy(wgConfigOriginal = "").validationError())
        // Not in play without the transport.
        assertNull(tcp.copy(tunnelEnabled = false).validationError())
    }

    @Test
    fun `a bind address WireGuard cannot reach is refused`() {
        listOf("192.168.1.5", "::1", "127.0.0.2").forEach {
            assertTrue(it, managed.copy(localBind = it).validationError()!!.contains("local bind"))
            assertNull(it, managed.copy(localBind = it, wgConfigOriginal = "").validationError())
        }
        listOf("", "127.0.0.1", "localhost", "0.0.0.0", "[::]").forEach {
            assertNull(it, managed.copy(localBind = it).validationError())
        }
    }

    @Test
    fun `a path prefix may start with a dash`() {
        // As two arguments, wstunnel takes the value for another option and refuses to start.
        val dashed = valid.copy(pathPrefix = "-x7Kq")

        assertTrue("--http-upgrade-path-prefix=-x7Kq" in dashed.toArguments())
        assertFalse(dashed.toArguments().contains("-x7Kq"))
        assertFalse(dashed.toRedactedCommandLine("libwstunnel.so").contains("x7Kq"))
    }

    @Test
    fun `credentials in the server URL do not reach the log`() {
        val line = valid.copy(serverUrl = "wss://me:pw@example.org:443")
            .toRedactedCommandLine("libwstunnel.so")

        assertFalse(line, line.contains("me:pw"))
        assertTrue(line, line.endsWith("@example.org:443"))
    }
}
