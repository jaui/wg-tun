package com.github.jaui.wgtun.data

import com.wireguard.config.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.zip.ZipInputStream

class ConfigExporterTest {

    private companion object {
        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        const val PUBLIC_KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="

        val CONF = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.44.0.2/32
            DNS = 192.168.77.53

            [Peer]
            PublicKey = $PUBLIC_KEY
            AllowedIPs = 10.44.0.0/24
            Endpoint = vpn.example.net:51820
            PersistentKeepalive = 25
        """.trimIndent()

        val PROFILE = Profile(
            id = 7,
            name = "Zuhause",
            serverUrl = "wss://vpn.example.net:443",
            pathPrefix = "s3cr3t",
            tlsVerify = true,
            mtu = 1420,
            // Derived from the name, so an export round-trips to exactly this.
            tunnelName = "Zuhause",
            wgConfigOriginal = CONF,
        )

        fun parse(text: String): Config = Config.parse(BufferedReader(StringReader(text)))
    }

    private fun unzip(bytes: ByteArray): Map<String, String> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes().decodeToString())
            }
        }
    }

    private fun zipOf(vararg profiles: Profile): Map<String, String> {
        val out = ByteArrayOutputStream()
        ConfigExporter.toZip(profiles.toList(), out)
        return unzip(out.toByteArray())
    }

    @Test
    fun `an exported conf is still a valid WireGuard config`() {
        // This is the entire justification for encoding the wstunnel settings as comments rather
        // than as a [WSTunnel] section: Config.parse throws UNKNOWN_SECTION on the latter, which
        // would make every export unreadable for wg-quick, for the official app -- and for the
        // importer in this very app.
        val exported = ConfigExporter.toConfText(PROFILE)

        // Compared through toWgQuickString rather than by object identity: Config does not
        // implement equals, so assertEquals on the parsed objects would always fail.
        assertEquals(parse(CONF).toWgQuickString(), parse(exported).toWgQuickString())
    }

    @Test
    fun `the wstunnel settings ride along in the export`() {
        val exported = ConfigExporter.toConfText(PROFILE)

        val settings = WsTunnelConf.parse(exported)!!
        assertEquals("wss://vpn.example.net:443", settings.serverUrl)
        assertEquals("s3cr3t", settings.pathPrefix)
        assertEquals(true, settings.tlsVerify)
        assertEquals(1420, settings.mtu)
    }

    @Test
    fun `export and re-import reproduce the profile`() {
        val exported = ConfigExporter.toConfText(PROFILE)

        val imported = ConfigImporter.import(
            ByteArrayInputStream(exported.toByteArray()),
            "whatever.conf",
        ).usable.single()

        // id belongs to the database, not to the file.
        assertEquals(PROFILE.copy(id = 0), imported.toProfile())
    }

    @Test
    fun `a re-export does not stack a second block`() {
        val once = ConfigExporter.toConfText(PROFILE)
        val roundTripped = ConfigImporter.import(
            ByteArrayInputStream(once.toByteArray()),
            "home.conf",
        ).usable.single().toProfile()

        assertEquals(once, ConfigExporter.toConfText(roundTripped.copy(id = PROFILE.id)))
    }

    @Test
    fun `a transport-only profile exports as the block alone and comes back as one`() {
        // tunnelName spelled out because it is derived from the name on every write, and a
        // hand-built Profile is the one place the two can be made to disagree.
        val relay = Profile(
            name = "relay",
            tunnelName = "relay",
            serverUrl = "wss://relay.example.net:443",
        )

        val exported = ConfigExporter.toConfText(relay)
        val imported = ConfigImporter.import(
            ByteArrayInputStream(exported.toByteArray()),
            "relay.conf",
        ).usable.single()

        assertNull(imported.problem)
        assertEquals("", imported.originalText)
        assertFalse(imported.toProfile().managesWireGuard)
        assertEquals(relay, imported.toProfile())
    }

    @Test
    fun `secrets can be withheld from an export`() {
        val exported = ConfigExporter.toConfText(PROFILE, includeSecrets = false)

        assertFalse(exported.contains("s3cr3t"))
        // The private key lives in the WireGuard half and is not ours to strip -- without it the
        // config is useless, and hiding it would produce an export that silently does not work.
        assertTrue(exported.contains(PRIVATE_KEY))
    }

    @Test
    fun `a zip holds one conf per profile, named after it`() {
        // "Büro" loses its umlaut: the official app names a tunnel after its file, and WireGuard's
        // name pattern is ASCII only. The real name rides in the block.
        val entries = zipOf(PROFILE, PROFILE.copy(id = 8, name = "Büro"))

        assertEquals(setOf("Zuhause.conf", "B-ro.conf"), entries.keys)
        assertEquals(ConfigExporter.toConfText(PROFILE), entries["Zuhause.conf"])
        assertEquals("Büro", WsTunnelConf.parse(entries["B-ro.conf"]!!)!!.name)
    }

    @Test
    fun `duplicate profile names get distinct entries`() {
        // WireGuard tunnel names are unique by construction; wg-tun profile names are not, and
        // two profiles called "Default" must not collapse into one entry.
        val entries = zipOf(Profile(name = "Default"), Profile(name = "Default"), Profile())

        assertEquals(setOf("Default.conf", "Default-2.conf", "Default-3.conf"), entries.keys)
    }

    @Test
    fun `a zip round-trips through the importer`() {
        val out = ByteArrayOutputStream()
        ConfigExporter.toZip(listOf(PROFILE, PROFILE.copy(id = 8, name = "Buero")), out)

        val result = ConfigImporter.import(ByteArrayInputStream(out.toByteArray()), null)

        assertEquals(2, result.usable.size)
        assertEquals(
            setOf("Zuhause", "Buero"),
            result.usable.map { it.toProfile().name }.toSet(),
        )
    }

    @Test
    fun `an import is announced under the name the profile gets`() {
        val out = ByteArrayOutputStream()
        ConfigExporter.toZip(listOf(PROFILE.copy(name = "Büro")), out)

        val tunnel = ConfigImporter.import(ByteArrayInputStream(out.toByteArray()), null)
            .usable.single()

        assertEquals("Büro", tunnel.name)
        assertEquals("Büro", tunnel.toProfile().name)
    }

    @Test
    fun `a nameless profile still gets a file name`() {
        assertEquals("profile.conf", ConfigExporter.fileName(Profile(name = "   ")))
        assertEquals("profile.conf", ConfigExporter.fileName(Profile(name = "///")))
    }
}
