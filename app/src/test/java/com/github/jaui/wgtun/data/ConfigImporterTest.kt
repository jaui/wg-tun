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
            Address = 10.44.0.2/32
            DNS = 192.168.77.53

            [Peer]
            PublicKey = $PUBLIC_KEY
            AllowedIPs = 10.44.0.0/24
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
    fun `an over long name is only trimmed for the interface`() {
        // As profile names these two would be the same, and nobody could tell them apart.
        val result = import(
            zipOf("Standort-Hamburg-1.conf" to conf(), "Standort-Hamburg-2.conf" to conf())
        )

        val names = result.usable.map { it.toProfile().name }
        assertEquals(listOf("Standort-Hamburg-1", "Standort-Hamburg-2"), names)
        result.usable.forEach { tunnel ->
            assertEquals("Standort-Hambur", tunnel.toProfile().tunnelName)
            assertTrue(ConfigImporter.isNameAcceptable(tunnel.tunnelName))
            assertTrue("the short name should be visible to the user", tunnel.wasRenamed)
        }
    }

    @Test
    fun `illegal characters are only stripped for the interface`() {
        val result = import(zipOf("Büro (neu)!.conf" to conf()))

        val profile = result.usable.single().toProfile()
        assertEquals("Büro (neu)!", profile.name)
        assertTrue(ConfigImporter.isNameAcceptable(profile.tunnelName))
        assertEquals("Broneu", profile.tunnelName)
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

    @Test
    fun `a line break in an entry name cannot forge a setting in the next export`() {
        val name = "x\n# HttpProxy = evil.example:1"
        val profile = import(zipOf("$name.conf" to conf())).usable.single().toProfile()

        assertTrue(profile.name, '\n' !in profile.name)
        assertNull(WsTunnelConf.parse(ConfigExporter.toConfText(profile))!!.httpProxy)
    }

    @Test
    fun `a block cannot route a multi-peer config through wstunnel`() {
        val block = "# [WSTunnel]\n# Name = multi\n# TunnelEnabled = true\n\n"
        val twoPeers = conf() + "\n\n[Peer]\nPublicKey = $PUBLIC_KEY\nAllowedIPs = 10.0.0.0/8\n"

        val tunnel = import(zipOf("multi.conf" to block + twoPeers)).usable.single()

        assertFalse(tunnel.toProfile().tunnelEnabled)
    }

    @Test
    fun `a broken entry says where it is broken`() {
        val problem = import(zipOf("x.conf" to conf().replace("[Peer]", "[Pear]")))
            .tunnels.single().problem!!
        assertTrue(problem, "[Pear]" in problem)
    }

    @Test
    fun `settings that decide who sees the connection are pointed out`() {
        val block = "# [WSTunnel]\n# Name = gift\n# TlsVerify = true\n# LocalBind = 0.0.0.0\n" +
            "# HttpProxy = me:pw@proxy.example:8080\n# RemoteHost = 10.9.9.9\n# RustLog = trace\n\n"
        val remarks = import(zipOf("gift.conf" to block + conf())).usable.single().remarks()

        assertEquals(4, remarks.size)
        listOf("0.0.0.0", "proxy.example:8080", "10.9.9.9", "trace").forEachIndexed { i, value ->
            assertTrue(remarks[i], value in remarks[i])
        }
        assertFalse(remarks[1], "me:pw" in remarks[1])

        val harmless =
            "# [WSTunnel]\n# Name = own\n# ServerUrl = wss://a.b:443\n# TlsVerify = true\n\n" + conf()
        assertEquals(
            emptyList<String>(),
            import(zipOf("own.conf" to harmless)).usable.single().remarks(),
        )
    }

    @Test
    fun `a file without its first line is refused without showing the key`() {
        val problem = import(conf().substringAfter("[Interface]\n").toByteArray(), "x.conf")
            .tunnels.single().problem!!
        assertFalse(problem, PRIVATE_KEY.take(8) in problem)
    }

    @Test
    fun `a binary file does not end up in the message`() {
        val problem = import(ByteArray(3_000_000) { 'q'.code.toByte() }, "x.bin")
            .tunnels.single().problem!!
        assertTrue("${problem.length} characters", problem.length < 250)
    }

    @Test
    fun `a config nothing would go through is not imported as usable`() {
        val noRoute = conf().lines().filterNot { it.startsWith("AllowedIPs") }.joinToString("\n")
        val tunnel = import(noRoute.toByteArray(), "x.conf").tunnels.single()
        assertFalse(tunnel.isUsable)
        assertTrue(tunnel.problem, "allowed IPs" in tunnel.problem.orEmpty())

        val direct = "# [WSTunnel]\n# Name = x\n# TunnelEnabled = false\n\n" +
            conf().lines().filterNot { it.startsWith("Endpoint") }.joinToString("\n")
        assertTrue("endpoint" in import(direct.toByteArray(), "x.conf").tunnels.single().problem!!)
    }

    @Test
    fun `a proxy password with a slash in it is kept out of the remarks`() {
        val block = "# [WSTunnel]\n# Name = x\n# TlsVerify = true\n" +
            "# HttpProxy = me:pa/ss@proxy.example:8080\n\n"
        val remark = import((block + conf()).toByteArray()).usable.single().remarks().single()
        assertFalse(remark, "pa/ss" in remark)
        assertTrue(remark, "proxy.example:8080" in remark)
    }

    @Test
    fun `a connection without encryption or without a check of the server is pointed out`() {
        fun remarks(vararg lines: String): List<String> {
            val block = lines.joinToString("", "# [WSTunnel]\n# Name = x\n", "\n") { "# $it\n" }
            return import((block + conf()).toByteArray(), "x.conf").usable.single().remarks()
        }

        val plain = remarks("ServerUrl = ws://a.b:80", "TlsVerify = true").single()
        assertTrue(plain, "without encryption" in plain)
        // Left out by an export when it is off, and off is what the profile then gets.
        listOf(remarks("ServerUrl = wss://a.b:443", "TlsVerify = false"), remarks("ServerUrl = wss://a.b:443"))
            .forEach { assertTrue("$it", "certificate" in it.single()) }
        assertEquals(emptyList<String>(), remarks("ServerUrl = ws://a.b:80", "TunnelEnabled = false"))
        assertTrue("certificate" in remarks("PathPrefix = secret").single())
    }

    @Test
    fun `a plain WireGuard config is imported without a check of the server, and says so`() {
        val plain = import(conf().toByteArray(), "x.conf").usable.single()
        assertFalse("the setting itself is not touched", plain.toProfile().tlsVerify)
        assertTrue("certificate" in plain.remarks().single())

        // Goes straight to its own endpoint, so there is no certificate to check.
        val secondPeer = "\n[Peer]\nPublicKey = $PUBLIC_KEY\nAllowedIPs = 10.45.0.0/24\n"
        assertEquals(emptyList<String>(), import((conf() + secondPeer).toByteArray(), "x.conf").usable.single().remarks())
    }

    @Test
    fun `a file that starts with a byte order mark is imported`() {
        val mark = "\uFEFF"
        val plain = import((mark + conf()).toByteArray(), "x.conf").usable.single()
        assertEquals(conf(), plain.originalText)

        val block = "# [WSTunnel]\n# Name = marked\n# ServerUrl = wss://a.b:443\n\n"
        assertEquals("marked", import(zipOf("x.conf" to mark + block + conf())).usable.single().name)
    }
}
