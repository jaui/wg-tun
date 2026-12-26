package com.github.jaui.wgtun.ui

import android.os.Bundle
import com.github.jaui.wgtun.data.LogRedactor
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.WgConfigForm
import com.github.jaui.wgtun.data.WgPeerForm

/**
 * Carries unsaved edits across the death of the process, minus everything secret.
 *
 * The saved instance state leaves the app: Android keeps it in the system process, for as long as
 * the task is in the recents list. Keys, the path prefix and proxy credentials have no business
 * there, so they are taken from the database again and whatever was typed is named as lost.
 *
 * Plain strings rather than the form as a `Serializable`. A release build renames its classes, so
 * the next version could not have read what this one wrote and would have crashed trying.
 */
internal object EditorState {

    /** @param stored the form as it was when the editor opened */
    fun save(form: FormState, stored: FormState): Bundle = Bundle().apply {
        for ((key, field) in TEXT_FIELDS) putString(key, field(form))
        putString(PROTO, form.proto.name)
        putBoolean(TLS_VERIFY, form.tlsVerify)
        putBoolean(TUNNEL_ENABLED, form.tunnelEnabled)
        if (!hasCredentials(form.serverUrl)) putString(SERVER_URL, form.serverUrl)

        val wg = form.wgForm?.takeIf { form.wgFormEdited }
        if (wg != null) {
            putBoolean(WG_EDITED, true)
            for ((key, field) in WG_FIELDS) putString(key, field(wg))
            for ((key, field) in PEER_FIELDS) {
                putStringArray(key, wg.peers.map(field).toTypedArray())
            }
        }
        putStringArray(LOST, lost(form, stored).toTypedArray())
    }

    /** @return the form to continue with, and the names of the entries that are missing from it */
    fun restore(saved: Bundle, stored: FormState): Pair<FormState, List<String>> {
        fun text(key: String, fallback: String) = saved.getString(key) ?: fallback

        val plain = stored.copy(
            name = text("name", stored.name),
            serverUrl = text(SERVER_URL, stored.serverUrl),
            localBind = text("localBind", stored.localBind),
            localPort = text("localPort", stored.localPort),
            remoteHost = text("remoteHost", stored.remoteHost),
            remotePort = text("remotePort", stored.remotePort),
            proto = Profile.Proto.entries.firstOrNull { it.name == saved.getString(PROTO) }
                ?: stored.proto,
            udpTimeoutSec = text("udpTimeoutSec", stored.udpTimeoutSec),
            tlsVerify = saved.getBoolean(TLS_VERIFY, stored.tlsVerify),
            sniOverride = text("sniOverride", stored.sniOverride),
            connectionRetryMaxBackoffSec =
                text("maxBackoffSec", stored.connectionRetryMaxBackoffSec),
            websocketPingFrequencySec = text("pingSec", stored.websocketPingFrequencySec),
            rustLog = text("rustLog", stored.rustLog),
            mtu = text("mtu", stored.mtu),
            tunnelEnabled = saved.getBoolean(TUNNEL_ENABLED, stored.tunnelEnabled),
        )
        val lost = saved.getStringArray(LOST).orEmpty().toList()
        if (!saved.getBoolean(WG_EDITED, false)) return plain to lost

        val base = stored.wgForm ?: WgConfigForm()
        val columns = PEER_FIELDS.keys.associateWith { saved.getStringArray(it).orEmpty() }
        val peers = columns.getValue(PEER_PUBLIC_KEY).indices.map { index ->
            fun column(key: String) = columns.getValue(key).getOrNull(index).orEmpty()
            val publicKey = column(PEER_PUBLIC_KEY)
            WgPeerForm(
                publicKey = publicKey,
                preSharedKey = base.preSharedKeyOf(publicKey),
                allowedIps = column("peerAllowedIps"),
                endpoint = column("peerEndpoints"),
                persistentKeepalive = column("peerKeepalives"),
            )
        }
        val wg = base.copy(
            addresses = text("wgAddresses", base.addresses),
            dnsServers = text("wgDns", base.dnsServers),
            listenPort = text("wgListenPort", base.listenPort),
            mtu = text("wgMtu", base.mtu),
            excludedApplications = text("wgExcluded", base.excludedApplications),
            includedApplications = text("wgIncluded", base.includedApplications),
            peers = peers.ifEmpty { base.peers },
        )
        return plain.withWgForm(wg) to lost
    }

    private fun lost(form: FormState, stored: FormState): List<String> = buildList {
        if (hasCredentials(form.serverUrl) && form.serverUrl != stored.serverUrl) add("server URL")
        if (form.pathPrefix != stored.pathPrefix) add("path prefix")
        if (form.httpProxy != stored.httpProxy) add("HTTP proxy")

        val wg = form.wgForm
        if (form.wgFormEdited && wg != null) {
            // A new profile's key was generated and never stored, so it is always among these.
            if (form.id == 0L || wg.privateKey != stored.wgForm?.privateKey) add("private key")
            val storedForm = stored.wgForm ?: WgConfigForm()
            if (wg.peers.any { it.preSharedKey != storedForm.preSharedKeyOf(it.publicKey) }) {
                add("pre-shared key")
            }
        } else if (form.wgConfig != stored.wgConfig) {
            add("raw configuration")
        }
    }

    private fun WgConfigForm.preSharedKeyOf(publicKey: String): String =
        peers.firstOrNull { it.publicKey == publicKey }?.preSharedKey.orEmpty()

    /** `wss://user:password@host` — everything else in the URL is an address, not a secret. */
    private fun hasCredentials(url: String): Boolean = LogRedactor.userInfoOf(url) != null

    private const val SERVER_URL = "serverUrl"
    private const val PROTO = "proto"
    private const val TLS_VERIFY = "tlsVerify"
    private const val TUNNEL_ENABLED = "tunnelEnabled"
    private const val WG_EDITED = "wgEdited"
    private const val PEER_PUBLIC_KEY = "peerPublicKeys"
    private const val LOST = "lost"

    private val TEXT_FIELDS: Map<String, (FormState) -> String> = mapOf(
        "name" to { it.name },
        "localBind" to { it.localBind },
        "localPort" to { it.localPort },
        "remoteHost" to { it.remoteHost },
        "remotePort" to { it.remotePort },
        "udpTimeoutSec" to { it.udpTimeoutSec },
        "sniOverride" to { it.sniOverride },
        "maxBackoffSec" to { it.connectionRetryMaxBackoffSec },
        "pingSec" to { it.websocketPingFrequencySec },
        "rustLog" to { it.rustLog },
        "mtu" to { it.mtu },
    )

    private val WG_FIELDS: Map<String, (WgConfigForm) -> String> = mapOf(
        "wgAddresses" to { it.addresses },
        "wgDns" to { it.dnsServers },
        "wgListenPort" to { it.listenPort },
        "wgMtu" to { it.mtu },
        "wgExcluded" to { it.excludedApplications },
        "wgIncluded" to { it.includedApplications },
    )

    private val PEER_FIELDS: Map<String, (WgPeerForm) -> String> = mapOf(
        PEER_PUBLIC_KEY to { it.publicKey },
        "peerAllowedIps" to { it.allowedIps },
        "peerEndpoints" to { it.endpoint },
        "peerKeepalives" to { it.persistentKeepalive },
    )
}
