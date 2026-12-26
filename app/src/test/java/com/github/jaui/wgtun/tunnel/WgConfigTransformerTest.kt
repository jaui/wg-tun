package com.github.jaui.wgtun.tunnel

import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WgConfigTransformerTest {

    private companion object {
        const val OWN_PACKAGE = "com.github.jaui.wgtun"
        const val LOCAL_PORT = 51820

        // Freshly generated throwaway keys -- these guard the parser, not a real tunnel.
        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        const val PUBLIC_KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="
        const val PRESHARED_KEY = "FpCyhws9cxwWoV4xELtfJvjJN+zQVRPISllRWgeopVE="

        /** Mirrors the shape of the real exported config: split tunnel, DNS, preshared key. */
        val EXPORTED = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.44.0.2/32
            DNS = 192.168.77.53, 192.168.77.50

            [Peer]
            PublicKey = $PUBLIC_KEY
            PresharedKey = $PRESHARED_KEY
            AllowedIPs = 10.44.0.0/24, 192.168.77.0/24
            Endpoint = example.myfritz.net:51820
            PersistentKeepalive = 25
        """.trimIndent()
    }

    private fun transform(config: String = EXPORTED) =
        WgConfigTransformer.tunnelled(config, LOCAL_PORT, OWN_PACKAGE)

    @Test
    fun `endpoint is redirected to the local wstunnel listener`() {
        val peer = transform().peers.single()
        val endpoint = peer.endpoint.get()

        assertEquals("127.0.0.1", endpoint.host)
        assertEquals(LOCAL_PORT, endpoint.port)
    }

    @Test
    fun `mtu defaults to the value the server uses`() {
        assertEquals(1280, transform().`interface`.mtu.get())
    }

    @Test
    fun `mtu can be overridden to measure the throughput trade-off`() {
        val result = WgConfigTransformer.tunnelled(EXPORTED, LOCAL_PORT, OWN_PACKAGE, mtu = 1420)
        assertEquals(1420, result.`interface`.mtu.get())
    }

    @Test
    fun `own package is excluded to break the routing loop`() {
        assertTrue(transform().`interface`.excludedApplications.contains(OWN_PACKAGE))
    }

    @Test
    fun `existing exclusions are kept`() {
        val withExclusion = EXPORTED.replace(
            "Address = 10.44.0.2/32",
            "Address = 10.44.0.2/32\nExcludedApplications = com.example.other",
        )
        val excluded = WgConfigTransformer
            .tunnelled(withExclusion, LOCAL_PORT, OWN_PACKAGE)
            .`interface`.excludedApplications

        assertTrue(excluded.contains("com.example.other"))
        assertTrue(excluded.contains(OWN_PACKAGE))
    }

    @Test
    fun `an include list drops our package instead of excluding it`() {
        // IncludedApplications and ExcludedApplications are mutually exclusive in WireGuard,
        // so with an include list the loop is broken by staying off it.
        val withInclude = EXPORTED.replace(
            "Address = 10.44.0.2/32",
            "Address = 10.44.0.2/32\nIncludedApplications = com.example.browser,$OWN_PACKAGE",
        )
        val result = WgConfigTransformer.tunnelled(withInclude, LOCAL_PORT, OWN_PACKAGE).`interface`

        assertTrue(result.includedApplications.contains("com.example.browser"))
        assertFalse(result.includedApplications.contains(OWN_PACKAGE))
        assertTrue(result.excludedApplications.isEmpty())
    }

    @Test
    fun `listen port is dropped so it cannot collide with the local listener`() {
        val withListenPort = EXPORTED.replace(
            "Address = 10.44.0.2/32",
            "Address = 10.44.0.2/32\nListenPort = 51820",
        )
        val result = WgConfigTransformer.tunnelled(withListenPort, LOCAL_PORT, OWN_PACKAGE)

        assertFalse(result.`interface`.listenPort.isPresent)
    }

    @Test
    fun `keepalive is set so the udp session survives the tunnel`() {
        assertEquals(25, transform().peers.single().persistentKeepalive.get())
    }

    @Test
    fun `addresses dns and keys survive the rewrite`() {
        val result = transform()

        assertEquals(PRIVATE_KEY, result.`interface`.keyPair.privateKey.toBase64())
        assertEquals(PUBLIC_KEY, result.peers.single().publicKey.toBase64())
        assertEquals(PRESHARED_KEY, result.peers.single().preSharedKey.get().toBase64())
        assertEquals(setOf("10.44.0.2/32"), result.`interface`.addresses.map { it.toString() }.toSet())
        assertEquals(2, result.`interface`.dnsServers.size)
        assertEquals(
            setOf("10.44.0.0/24", "192.168.77.0/24"),
            result.peers.single().allowedIps.map { it.toString() }.toSet(),
        )
    }

    @Test
    fun `an already tunnelled config is idempotent`() {
        // Re-importing the tunnelled variant must not drift -- the original text stays the
        // source of truth, but users will paste whichever file they have to hand.
        val alreadyTunnelled = EXPORTED.replace(
            "Endpoint = example.myfritz.net:51820",
            "Endpoint = 127.0.0.1:51820",
        )
        val result = WgConfigTransformer.tunnelled(alreadyTunnelled, LOCAL_PORT, OWN_PACKAGE)

        assertEquals("127.0.0.1", result.peers.single().endpoint.get().host)
        assertEquals(LOCAL_PORT, result.peers.single().endpoint.get().port)
    }

    @Test
    fun `multi peer configs are rejected with a clear reason`() {
        val twoPeers = EXPORTED + "\n\n[Peer]\nPublicKey = $PUBLIC_KEY\nAllowedIPs = 10.0.0.0/8\n"
        val error = runCatching { WgConfigTransformer.tunnelled(twoPeers, LOCAL_PORT, OWN_PACKAGE) }
            .exceptionOrNull()

        assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("2 peers"))
    }

    @Test
    fun `the original endpoint can be read back to prefill the server fields`() {
        val (host, port) = WgConfigTransformer.originalEndpoint(EXPORTED)!!

        assertEquals("example.myfritz.net", host)
        assertEquals(51820, port)
    }

    // -- holding traffic back ---------------------------------------------------------------

    @Test
    fun `a block claims the same traffic and has nowhere to send it`() {
        val blocked = WgConfigTransformer.blocking(EXPORTED, OWN_PACKAGE)
        val tunnelled = transform()

        assertEquals(tunnelled.`interface`.addresses, blocked.`interface`.addresses)
        assertEquals(tunnelled.`interface`.dnsServers, blocked.`interface`.dnsServers)
        assertEquals(
            tunnelled.peers.map { it.allowedIps },
            blocked.peers.map { it.allowedIps },
        )
        assertTrue(blocked.peers.none { it.endpoint.isPresent })
        assertTrue(blocked.peers.none { it.persistentKeepalive.isPresent })
        // Otherwise the app itself could not reach the server any more to try again.
        assertTrue(OWN_PACKAGE in blocked.`interface`.excludedApplications)
    }

    @Test
    fun `a block keeps to the apps the profile is meant for`() {
        val config = EXPORTED.replace(
            "Address = 10.44.0.2/32",
            "Address = 10.44.0.2/32\nIncludedApplications = com.example.one",
        )
        assertEquals(
            setOf("com.example.one"),
            WgConfigTransformer.blocking(config, OWN_PACKAGE).`interface`.includedApplications,
        )
    }

    // -- saying what is wrong ---------------------------------------------------------------

    private fun complaint(config: String): String =
        WgConfigTransformer.describe(
            assertThrows(BadConfigException::class.java) {
                Config.parse(config.byteInputStream())
            }
        )

    @Test
    fun `a broken config is described by its place rather than as null`() {
        assertEquals(
            "Peer / AllowedIPs is not a valid value: \"99\".",
            complaint(EXPORTED.replace("10.44.0.0/24", "10.44.0.0/99")),
        )
        assertEquals(
            "Interface / PrivateKey is not a valid key.",
            complaint(EXPORTED.replace(PRIVATE_KEY, "tooshort")),
        )
        assertEquals(
            "Peer / PublicKey is missing.",
            complaint(EXPORTED.replace("PublicKey = $PUBLIC_KEY\n", "")),
        )
    }

    @Test
    fun `no complaint ever quotes a key`() {
        val broken = listOf(
            EXPORTED.replace("PrivateKey = ", "PrivateKey "),
            EXPORTED.replace(PRIVATE_KEY, PRIVATE_KEY.dropLast(3)),
            EXPORTED.replace(PRESHARED_KEY, PRESHARED_KEY.dropLast(3)),
        )
        for (config in broken) {
            val text = complaint(config)
            assertFalse(text, PRIVATE_KEY.take(20) in text || PRESHARED_KEY.take(20) in text)
        }
    }
}
