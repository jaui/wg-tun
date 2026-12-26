package com.github.jaui.wgtun.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore

internal val Context.dataStore by preferencesDataStore(name = "wgtun_settings")

/**
 * Reads the single configuration that phases 1–3 stored directly in DataStore.
 *
 * Kept only so [ProfileRepository.migrateLegacySettingsIfNeeded] can lift an existing setup into
 * the profile table. Nothing writes these keys any more.
 */
internal object LegacySettings {

    private val serverUrl = stringPreferencesKey("server_url")
    private val pathPrefix = stringPreferencesKey("path_prefix")
    private val localPort = intPreferencesKey("local_port")
    private val remoteHost = stringPreferencesKey("remote_host")
    private val remotePort = intPreferencesKey("remote_port")
    private val udpTimeoutSec = intPreferencesKey("udp_timeout_sec")
    private val rustLog = stringPreferencesKey("rust_log")
    private val wgConfig = stringPreferencesKey("wg_config")
    private val mtu = intPreferencesKey("mtu")
    private val tunnelName = stringPreferencesKey("tunnel_name")

    private val all = listOf(
        serverUrl, pathPrefix, localPort, remoteHost, remotePort, udpTimeoutSec, rustLog, wgConfig,
        mtu, tunnelName,
    )

    fun isPresent(prefs: Preferences): Boolean = all.any { it in prefs }

    fun clear(prefs: MutablePreferences) = all.forEach { prefs -= it }

    /**
     * @return a profile built from the old keys, or null if nothing worth keeping was stored —
     *         an untouched install should not end up with a meaningless empty profile.
     */
    fun read(prefs: Preferences): Profile? {
        val url = prefs[serverUrl].orEmpty()
        val config = prefs[wgConfig].orEmpty()
        if (url.isBlank() && config.isBlank()) return null

        val defaults = Profile()
        return Profile(
            name = "Imported",
            serverUrl = url,
            pathPrefix = prefs[pathPrefix].orEmpty(),
            localPort = prefs[localPort] ?: defaults.localPort,
            remoteHost = prefs[remoteHost] ?: defaults.remoteHost,
            remotePort = prefs[remotePort] ?: defaults.remotePort,
            udpTimeoutSec = prefs[udpTimeoutSec] ?: defaults.udpTimeoutSec,
            rustLog = prefs[rustLog] ?: defaults.rustLog,
            wgConfigOriginal = config,
            mtu = prefs[mtu] ?: defaults.mtu,
            tunnelName = prefs[tunnelName] ?: defaults.tunnelName,
            // The old build had no certificate verification and no such setting. Turning it on
            // during a migration could break a working setup silently, so the previous
            // behaviour is preserved and the user can opt in.
            tlsVerify = false,
        )
    }
}
