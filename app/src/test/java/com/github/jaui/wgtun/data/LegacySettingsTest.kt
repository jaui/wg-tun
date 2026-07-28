package com.github.jaui.wgtun.data

import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The migration path from the phase 1–3 single configuration into the profile table.
 *
 * Worth testing because it only ever runs once, on a device that already has a working setup —
 * exactly the situation where getting it wrong is least recoverable and least noticed.
 */
class LegacySettingsTest {

    private fun prefs(vararg pairs: androidx.datastore.preferences.core.Preferences.Pair<*>) =
        preferencesOf(*pairs)

    @Test
    fun `an untouched install migrates nothing`() {
        // Otherwise every fresh install would start with a meaningless empty profile.
        assertNull(LegacySettings.read(prefs()))
    }

    @Test
    fun `a stored server url is enough to migrate`() {
        val migrated = LegacySettings.read(
            prefs(stringPreferencesKey("server_url") to "wss://example.org:443")
        )

        assertNotNull(migrated)
        assertEquals("wss://example.org:443", migrated!!.serverUrl)
    }

    @Test
    fun `a stored WireGuard config alone is enough to migrate`() {
        val migrated = LegacySettings.read(
            prefs(stringPreferencesKey("wg_config") to "[Interface]\n")
        )

        assertNotNull(migrated)
        assertEquals("[Interface]\n", migrated!!.wgConfigOriginal)
    }

    @Test
    fun `every stored field is carried over`() {
        val migrated = LegacySettings.read(
            prefs(
                stringPreferencesKey("server_url") to "wss://example.org:443",
                stringPreferencesKey("path_prefix") to "secret",
                intPreferencesKey("local_port") to 51821,
                stringPreferencesKey("remote_host") to "10.0.0.1",
                intPreferencesKey("remote_port") to 51822,
                intPreferencesKey("udp_timeout_sec") to 7,
                stringPreferencesKey("rust_log") to "debug",
                stringPreferencesKey("wg_config") to "[Interface]\n",
                intPreferencesKey("mtu") to 1420,
                stringPreferencesKey("tunnel_name") to "home",
            )
        )!!

        assertEquals("secret", migrated.pathPrefix)
        assertEquals(51821, migrated.localPort)
        assertEquals("10.0.0.1", migrated.remoteHost)
        assertEquals(51822, migrated.remotePort)
        assertEquals(7, migrated.udpTimeoutSec)
        assertEquals("debug", migrated.rustLog)
        assertEquals(1420, migrated.mtu)
        assertEquals("home", migrated.tunnelName)
    }

    @Test
    fun `missing fields fall back to the profile defaults`() {
        val migrated = LegacySettings.read(
            prefs(stringPreferencesKey("server_url") to "wss://example.org:443")
        )!!
        val defaults = Profile()

        assertEquals(defaults.localPort, migrated.localPort)
        assertEquals(defaults.remoteHost, migrated.remoteHost)
        assertEquals(defaults.mtu, migrated.mtu)
    }

    @Test
    fun `certificate verification stays off so a working setup is not broken`() {
        // The old build passed no --tls-verify-certificate at all. Switching it on during a
        // silent migration could break a connection that worked yesterday; the user opts in.
        val migrated = LegacySettings.read(
            prefs(stringPreferencesKey("server_url") to "wss://example.org:443")
        )!!

        assertFalse(migrated.tlsVerify)
    }
}
