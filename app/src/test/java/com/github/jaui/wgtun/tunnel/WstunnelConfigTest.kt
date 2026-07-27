package com.github.jaui.wgtun.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WstunnelConfigTest {

    private val valid = WstunnelConfig(
        serverUrl = "wss://example.org:443",
        pathPrefix = "s3cret-prefix",
        localPort = 51820,
        remoteHost = "127.0.0.1",
        remotePort = 51820,
        udpTimeoutSec = 0,
        rustLog = "info",
    )

    @Test
    fun `arguments match the reference command line`() {
        assertEquals(
            listOf(
                "client",
                "--http-upgrade-path-prefix", "s3cret-prefix",
                "-L", "udp://51820:127.0.0.1:51820?timeout_sec=0",
                "wss://example.org:443",
            ),
            valid.toArguments(),
        )
    }

    @Test
    fun `local and remote ports are kept apart in the forwarding spec`() {
        val config = valid.copy(localPort = 51821, remotePort = 51820)
        val forwarding = config.toArguments()[config.toArguments().indexOf("-L") + 1]
        assertEquals("udp://51821:127.0.0.1:51820?timeout_sec=0", forwarding)
    }

    @Test
    fun `redacted command line never contains the path prefix`() {
        val redacted = valid.toRedactedCommandLine("libwstunnel.so")
        assertFalse("secret leaked into the log", redacted.contains("s3cret-prefix"))
        assertTrue(redacted.contains("<path-prefix:13 chars>"))
        // The rest must stay readable, otherwise the log is useless for debugging.
        assertTrue(redacted.contains("wss://example.org:443"))
        assertTrue(redacted.contains("udp://51820:127.0.0.1:51820?timeout_sec=0"))
    }

    @Test
    fun `redaction is positional and leaves colliding arguments alone`() {
        // A prefix that happens to equal the local port must not blank out the port itself.
        val collides = valid.copy(pathPrefix = "51820")
        val redacted = collides.toRedactedCommandLine("libwstunnel.so")
        assertTrue(redacted.contains("<path-prefix:5 chars>"))
        assertTrue(
            "the forwarding spec must survive redaction",
            redacted.contains("udp://51820:127.0.0.1:51820?timeout_sec=0"),
        )
    }

    @Test
    fun `a complete config validates`() {
        assertNull(valid.validationError())
    }

    @Test
    fun `incomplete or malformed configs are rejected`() {
        assertNotNull(valid.copy(serverUrl = "").validationError())
        assertNotNull(valid.copy(serverUrl = "https://example.org").validationError())
        assertNotNull(valid.copy(pathPrefix = "  ").validationError())
        assertNotNull(valid.copy(localPort = 0).validationError())
        assertNotNull(valid.copy(localPort = 70000).validationError())
        assertNotNull(valid.copy(remoteHost = "").validationError())
        assertNotNull(valid.copy(remotePort = -1).validationError())
        assertNotNull(valid.copy(udpTimeoutSec = -1).validationError())
    }

    @Test
    fun `plain ws is allowed alongside wss`() {
        assertNull(valid.copy(serverUrl = "ws://example.org:80").validationError())
    }

    @Test
    fun `defaults describe the existing termux setup`() {
        val defaults = WstunnelConfig.DEFAULT
        assertEquals(51820, defaults.localPort)
        assertEquals(51820, defaults.remotePort)
        // The server runs with --restrict-to localhost:51820, so from its point of view the
        // destination is its own loopback -- not the public address from the WireGuard config.
        assertEquals("127.0.0.1", defaults.remoteHost)
        // WireGuard has no connection teardown, so the UDP session must not time out.
        assertEquals(0, defaults.udpTimeoutSec)
    }
}
