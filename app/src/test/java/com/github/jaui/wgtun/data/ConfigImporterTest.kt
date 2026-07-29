package com.github.jaui.wgtun.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ConfigImporterTest {

    private companion object {
        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        const val PUBLIC_KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="

        fun conf(endpoint: String = "vpn.example.net:51820") = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.10.10.2/32
            DNS = 192.168.1.204

            [Peer]
            PublicKey = $PUBLIC_KEY
            AllowedIPs = 10.10.10.0/24
            Endpoint = $endpoint
            PersistentKeepalive = 25
        """.trimIndent()
    }

    /** Builds a ZIP shaped like the WireGuard app's export: flat, one .conf per tunnel. */
    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun import(bytes: ByteArray, name: String? = null) =
        ConfigImporter.import(ByteArrayInputStream(bytes), name)

    @Test
    fun `a plain conf file is imported and named after the file`() {
        val result = import(conf().toByteArray(), "home.conf")

        assertEquals(1, result.usable.size)
        assertEquals("home", result.usable.single().name)
        assertEquals(conf(), result.usable.single().originalText)
    }

    @Test
    fun `a zip export yields one tunnel per entry`() {
        val result = import(zipOf("home.conf" to conf(), "office.conf" to conf()))

        assertEquals(2, result.usable.size)
        assertEquals(setOf("home", "office"), result.usable.map { it.name }.toSet())
    }

    @Test
    fun `zip detection is by content, not by file name`() {
        // Providers report wildly inconsistent MIME types and names, so the magic bytes decide.
        val result = import(zipOf("home.conf" to conf()), "export.bin")

        assertEquals(1, result.usable.size)
        assertEquals("home", result.usable.single().name)
    }

    @Test
    fun `the original text is preserved verbatim`() {
        // It stays the source of truth; the tunnelled variant is derived on each start.
        val original = conf()
        val result = import(zipOf("home.conf" to original))

        assertEquals(original, result.usable.single().originalText)
    }

    @Test
    fun `the endpoint host is exposed but the port is not`() {
        // The host pre-fills the server field. The port is WireGuard's UDP port and says
        // nothing about where wstunnel listens, so it is deliberately not carried over.
        val result = import(zipOf("home.conf" to conf("vpn.example.net:51820")))

        assertEquals("vpn.example.net", result.usable.single().endpointHost)
    }

    @Test
    fun `non conf entries are skipped with a reason`() {
        val result = import(zipOf("home.conf" to conf(), "readme.txt" to "hello"))

        assertEquals(1, result.usable.size)
        assertEquals(1, result.skipped.size)
        assertTrue(result.skipped.single().contains("readme.txt"))
    }

    @Test
    fun `directory entries do not become tunnels`() {
        val result = import(zipOf("folder/" to "", "folder/home.conf" to conf()))

        assertEquals(1, result.usable.size)
        assertEquals("home", result.usable.single().name)
    }

    @Test
    fun `a path traversal entry name cannot escape anywhere`() {
        // Nothing is written to disk, and only the base name is used.
        val result = import(zipOf("../../../etc/evil.conf" to conf()))

        assertEquals("evil", result.usable.single().name)
    }

    @Test
    fun `a broken entry is reported without losing the good ones`() {
        val result = import(zipOf("good.conf" to conf(), "broken.conf" to "this is not a config"))

        assertEquals(1, result.usable.size)
        assertEquals("good", result.usable.single().name)

        val broken = result.tunnels.single { it.name == "broken" }
        assertFalse(broken.isUsable)
        assertNotNull(broken.problem)
    }

    @Test
    fun `a multi peer config is imported as a direct profile rather than refused`() {
        // It is perfectly valid WireGuard; it just cannot be routed through wstunnel, because the
        // forwarder points a single endpoint at the local listener. Rejecting it outright would
        // make this app worse than the official one at a case that app handles fine.
        val twoPeers = conf() + "\n\n[Peer]\nPublicKey = $PUBLIC_KEY\nAllowedIPs = 10.0.0.0/8\n"
        val result = import(zipOf("multi.conf" to twoPeers))

        val tunnel = result.tunnels.single()
        assertTrue(tunnel.isUsable)
        assertNull(tunnel.problem)
        assertEquals(2, tunnel.peerCount)
        assertFalse(tunnel.tunnellable)
        assertFalse(tunnel.toProfile().tunnelEnabled)
    }

    @Test
    fun `a single peer config stays tunnellable`() {
        val tunnel = import(zipOf("home.conf" to conf())).usable.single()

        assertTrue(tunnel.tunnellable)
        assertTrue(tunnel.toProfile().tunnelEnabled)
    }

    @Test
    fun `an over long name is trimmed to what WireGuard accepts`() {
        val result = import(zipOf("a-very-long-tunnel-name-indeed.conf" to conf()))

        val tunnel = result.usable.single()
        assertTrue("name is ${tunnel.name.length} chars", tunnel.name.length <= 15)
        assertTrue(ConfigImporter.isNameAcceptable(tunnel.name))
        assertTrue("the rename should be visible to the user", tunnel.wasRenamed)
    }

    @Test
    fun `illegal characters are stripped from the name`() {
        val result = import(zipOf("my tunnel!.conf" to conf()))

        val tunnel = result.usable.single()
        assertTrue(ConfigImporter.isNameAcceptable(tunnel.name))
        assertEquals("mytunnel", tunnel.name)
    }

    @Test
    fun `an oversized entry is skipped rather than read into memory`() {
        val huge = "x".repeat(ConfigImporter.MAX_ENTRY_BYTES + 1024)
        val result = import(zipOf("home.conf" to conf(), "huge.conf" to huge))

        assertEquals(1, result.usable.size)
        assertTrue(result.skipped.single().contains("huge.conf"))
    }

    @Test
    fun `an archive with too many entries stops at the cap`() {
        val many = (1..ConfigImporter.MAX_ENTRIES + 10)
            .map { "t$it.conf" to conf() }
            .toTypedArray()
        val result = import(zipOf(*many))

        assertTrue(
            "expected at most ${ConfigImporter.MAX_ENTRIES} entries, got ${result.tunnels.size}",
            result.tunnels.size <= ConfigImporter.MAX_ENTRIES,
        )
    }

    @Test
    fun `an empty zip yields nothing and says so`() {
        val result = import(zipOf())

        assertTrue(result.isEmpty)
        assertTrue(result.usable.isEmpty())
    }

    @Test
    fun `garbage input is reported as unusable rather than throwing`() {
        val result = import("not a config at all".toByteArray(), "junk.conf")

        assertEquals(1, result.tunnels.size)
        assertNotNull(result.tunnels.single().problem)
        assertNull(result.tunnels.single().endpointHost)
    }
}
