package com.github.jaui.wgtun.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.github.jaui.wgtun.tunnel.WstunnelConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "wgtun_settings")

/**
 * Persists the single wstunnel configuration.
 *
 * Deliberately DataStore and not Room: phase 4 introduces multiple profiles and brings Room with
 * it. For one set of fields a database would be scaffolding without a building.
 *
 * Nothing is compiled into the app -- the path prefix is a shared secret and stays on the device.
 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val serverUrl = stringPreferencesKey("server_url")
        val pathPrefix = stringPreferencesKey("path_prefix")
        val localPort = intPreferencesKey("local_port")
        val remoteHost = stringPreferencesKey("remote_host")
        val remotePort = intPreferencesKey("remote_port")
        val udpTimeoutSec = intPreferencesKey("udp_timeout_sec")
        val rustLog = stringPreferencesKey("rust_log")
        val wgConfig = stringPreferencesKey("wg_config")
        val mtu = intPreferencesKey("mtu")
        val tunnelName = stringPreferencesKey("tunnel_name")
    }

    val config: Flow<WstunnelConfig> = context.dataStore.data.map { prefs ->
        val defaults = WstunnelConfig.DEFAULT
        WstunnelConfig(
            serverUrl = prefs[Keys.serverUrl] ?: defaults.serverUrl,
            pathPrefix = prefs[Keys.pathPrefix] ?: defaults.pathPrefix,
            localPort = prefs[Keys.localPort] ?: defaults.localPort,
            remoteHost = prefs[Keys.remoteHost] ?: defaults.remoteHost,
            remotePort = prefs[Keys.remotePort] ?: defaults.remotePort,
            udpTimeoutSec = prefs[Keys.udpTimeoutSec] ?: defaults.udpTimeoutSec,
            rustLog = prefs[Keys.rustLog] ?: defaults.rustLog,
            wgConfig = prefs[Keys.wgConfig] ?: defaults.wgConfig,
            mtu = prefs[Keys.mtu] ?: defaults.mtu,
            tunnelName = prefs[Keys.tunnelName] ?: defaults.tunnelName,
        )
    }

    suspend fun current(): WstunnelConfig = config.first()

    suspend fun save(config: WstunnelConfig) {
        context.dataStore.edit { prefs ->
            prefs[Keys.serverUrl] = config.serverUrl
            prefs[Keys.pathPrefix] = config.pathPrefix
            prefs[Keys.localPort] = config.localPort
            prefs[Keys.remoteHost] = config.remoteHost
            prefs[Keys.remotePort] = config.remotePort
            prefs[Keys.udpTimeoutSec] = config.udpTimeoutSec
            prefs[Keys.rustLog] = config.rustLog
            prefs[Keys.wgConfig] = config.wgConfig
            prefs[Keys.mtu] = config.mtu
            prefs[Keys.tunnelName] = config.tunnelName
        }
    }
}
