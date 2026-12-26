package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.ConfigImporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Checks the transformer against the operator's own exported configs in `config/`.
 *
 * That directory is gitignored because it holds real keys, so this test skips itself whenever
 * the files are absent — on CI, on a fresh clone, for anyone else. It exists because synthetic
 * fixtures only prove the transformer is self-consistent, not that it matches the config that
 * actually works in production.
 *
 * Nothing from these files is ever printed. That rules out `assertEquals` for anything that comes
 * out of them: it puts both values into the test report when they differ. See [assertSame].
 */
class RealConfigRealityCheckTest {

    private companion object {
        const val OWN_PACKAGE = "com.github.jaui.wgtun"
        const val LOCAL_PORT = 51820
    }

    /** Says that [what] is different, but not what either of the two is. */
    private fun assertSame(what: String, expected: Any?, actual: Any?) =
        assertTrue("$what is different", expected == actual)

    // Unit tests run with the module directory as working directory.
    private val direct = File("../config/wg.conf")
    private val tunnelledByHand = File("../config/wg-tunnel.conf")

    @Test
    fun theDirectConfigParsesAndCanBeTunnelled() {
        assumeTrue("config/wg.conf not present - skipping", direct.exists())

        val result = WgConfigTransformer.tunnelled(direct.readText(), LOCAL_PORT, OWN_PACKAGE)

        assertSame("the host", "127.0.0.1", result.peers.single().endpoint.get().host)
        assertSame("the port", LOCAL_PORT, result.peers.single().endpoint.get().port)
        assertTrue(result.`interface`.excludedApplications.contains(OWN_PACKAGE))
    }

    /**
     * The generated config must line up with the hand-written one that is known to work, on
     * everything that matters for the handshake. MTU is expected to differ: the hand-written
     * file leaves it at the default, this app pins 1280 against fragmentation.
     */
    @Test
    fun theGeneratedConfigMatchesTheHandWrittenTunnelledOne() {
        assumeTrue("config/*.conf not present - skipping", direct.exists() && tunnelledByHand.exists())

        val generated = WgConfigTransformer.tunnelled(direct.readText(), LOCAL_PORT, OWN_PACKAGE)
        val reference = com.wireguard.config.Config.parse(tunnelledByHand.bufferedReader())

        assertSame(
            "the interface's key",
            reference.`interface`.keyPair.publicKey,
            generated.`interface`.keyPair.publicKey,
        )
        assertSame("the address", reference.`interface`.addresses, generated.`interface`.addresses)
        assertSame("the DNS server", reference.`interface`.dnsServers, generated.`interface`.dnsServers)

        val referencePeer = reference.peers.single()
        val generatedPeer = generated.peers.single()
        assertSame("the peer's key", referencePeer.publicKey, generatedPeer.publicKey)
        assertSame("the pre-shared key", referencePeer.preSharedKey, generatedPeer.preSharedKey)
        assertSame("what is allowed", referencePeer.allowedIps, generatedPeer.allowedIps)
        assertSame(
            "the endpoint",
            referencePeer.endpoint.get().host to referencePeer.endpoint.get().port,
            generatedPeer.endpoint.get().host to generatedPeer.endpoint.get().port,
        )
        assertSame("the keepalive", referencePeer.persistentKeepalive, generatedPeer.persistentKeepalive)
    }

    /**
     * Feeds the real configs through the importer the same way the WireGuard app's ZIP export
     * would: flat, one `.conf` per tunnel, file name = tunnel name.
     */
    @Test
    fun theRealConfigsSurviveAZipImport() {
        assumeTrue("config/*.conf not present - skipping", direct.exists() && tunnelledByHand.exists())

        val zipped = ByteArrayOutputStream()
        ZipOutputStream(zipped).use { zip ->
            listOf(direct, tunnelledByHand).forEach { file ->
                zip.putNextEntry(ZipEntry(file.name))
                zip.write(file.readBytes())
                zip.closeEntry()
            }
        }

        val result = ConfigImporter.import(ByteArrayInputStream(zipped.toByteArray()), null)

        assertEquals("both configs should import cleanly", 2, result.usable.size)
        assertEquals(setOf("wg", "wg-tunnel"), result.usable.map { it.name }.toSet())

        // The direct config still carries the public endpoint; the host pre-fills the server
        // field, while the forwarding target stays untouched at the server's own loopback.
        val fromDirect = result.usable.single { it.name == "wg" }
        assertNotNull("the endpoint host should be available for pre-filling", fromDirect.endpointHost)
        assertSame("the text", direct.readText(), fromDirect.originalText)

        // And the imported text must still transform into something usable.
        val transformed = WgConfigTransformer.tunnelled(fromDirect.originalText, LOCAL_PORT, OWN_PACKAGE)
        assertSame("the host", "127.0.0.1", transformed.peers.single().endpoint.get().host)
    }
}
