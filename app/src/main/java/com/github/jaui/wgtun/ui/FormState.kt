package com.github.jaui.wgtun.ui

import com.github.jaui.wgtun.data.ImportedTunnel
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.WgConfigForm
import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.github.jaui.wgtun.tunnel.WgTunnel

/**
 * String-backed mirror of [Profile], so a half-typed number does not have to be a valid Int.
 *
 * Every numeric field falls back to the profile default when it cannot be parsed; the real
 * complaint comes from [Profile.validationError], which the editor shows before saving.
 */
internal data class FormState(
    val id: Long = 0,
    val name: String = "Default",

    val serverUrl: String = "",
    val pathPrefix: String = "",
    val localBind: String = Profile.LOOPBACK,
    val localPort: String = "51820",
    val remoteHost: String = Profile.LOOPBACK,
    val remotePort: String = "51820",
    val proto: Profile.Proto = Profile.Proto.UDP,
    val udpTimeoutSec: String = "0",
    val tlsVerify: Boolean = false,
    val sniOverride: String = "",
    val httpProxy: String = "",
    val connectionRetryMaxBackoffSec: String = "30",
    val websocketPingFrequencySec: String = "30",
    val rustLog: String = "info",

    /** The `.conf` text, verbatim. Stays the source of truth unless [wgFormEdited] says otherwise. */
    val wgConfig: String = "",
    /** The same config as structured fields, or null when it does not parse. */
    val wgForm: WgConfigForm? = WgConfigForm(),
    /**
     * Whether a structured field has actually been touched.
     *
     * The pivot of the whole editor. Re-serialising through `Config.Builder` loses comments and
     * field order, and an imported config that the user only looked at must come back out exactly
     * as it went in. So the raw text wins until the moment somebody edits a field, and only then
     * does [wgForm] become the source of truth.
     */
    val wgFormEdited: Boolean = false,
    /** Whether [wgConfig] was typed over here, as opposed to being what is stored. */
    val wgConfigEdited: Boolean = false,

    val mtu: String = WgConfigTransformer.TUNNELLED_MTU.toString(),
    val tunnelEnabled: Boolean = true,
) {

    /**
     * The network interface's name, derived from [name].
     *
     * Not a field of its own any more: two name inputs next to each other were read as duplicates
     * of one another, and the second one had no decision in it that the first did not already
     * make. Shown in the editor as feedback under the profile name, never as a second input.
     */
    val tunnelName: String get() = WgTunnel.sanitiseName(name.trim())

    /** The config text as it would be saved. */
    val effectiveWgConfig: String
        get() {
            val form = wgForm
            if (!wgFormEdited || form == null) return wgConfig
            return runCatching { form.toConfigText() }.getOrDefault(wgConfig)
        }

    fun toProfile(): Profile {
        val defaults = Profile()
        return Profile(
            id = id,
            name = name.trim(),
            serverUrl = serverUrl,
            pathPrefix = pathPrefix,
            localBind = localBind,
            localPort = localPort.toIntOrNull() ?: 0,
            remoteHost = remoteHost,
            remotePort = remotePort.toIntOrNull() ?: 0,
            proto = proto,
            udpTimeoutSec = udpTimeoutSec.toIntOrNull() ?: 0,
            tlsVerify = tlsVerify,
            sniOverride = sniOverride,
            httpProxy = httpProxy,
            connectionRetryMaxBackoffSec = connectionRetryMaxBackoffSec.toIntOrNull()
                ?: defaults.connectionRetryMaxBackoffSec,
            websocketPingFrequencySec = websocketPingFrequencySec.toIntOrNull()
                ?: defaults.websocketPingFrequencySec,
            rustLog = rustLog,
            wgConfigOriginal = effectiveWgConfig,
            tunnelName = tunnelName,
            mtu = mtu.toIntOrNull() ?: defaults.mtu,
            tunnelEnabled = isTunnelled,
        )
    }

    /** Replaces the raw config text, re-deriving the structured view from it. */
    fun withRawConfig(text: String): FormState =
        copy(
            wgConfig = text,
            wgForm = WgConfigForm.from(text),
            wgFormEdited = false,
            wgConfigEdited = true,
        )

    /** Records an edit to a structured field, which makes [wgForm] the source of truth. */
    fun withWgForm(form: WgConfigForm): FormState = copy(wgForm = form, wgFormEdited = true)

    /**
     * Takes over an imported tunnel.
     *
     * Delegates to [ImportedTunnel.toProfile], which is also what the list screen imports
     * through — the merge rules are subtle enough (see there) that a second copy of them here
     * would drift.
     *
     * Round-tripping through [Profile] costs a half-typed number its exact text, since
     * [toProfile] coerces what it cannot parse. Acceptable: an import replaces the form anyway.
     */
    fun applyImported(tunnel: ImportedTunnel): FormState = from(tunnel.toProfile(toProfile()))

    /**
     * Everything [Profile.validationError] complains about, plus the WireGuard half.
     *
     * The WireGuard half is checked against [isTunnelled], because the one-peer rule is a
     * wstunnel constraint rather than a WireGuard one — see [WgConfigForm.validationError].
     *
     * Only checked once it has been touched, by field or as text. What was stored before keeps
     * being saveable, so that an old broken config does not stand in the way of a rename.
     */
    fun validationError(): String? = toProfile().validationError() ?: when {
        wgFormEdited && wgForm != null -> wgForm.validationError(tunnelled = isTunnelled)
        wgConfigEdited -> wgConfigProblem()
        else -> null
    }

    /**
     * Why WireGuard would refuse [effectiveWgConfig] at start time, or null if it would not.
     *
     * Goes through the very transformation a start applies, so nothing is reported that a direct
     * profile has no trouble with.
     */
    fun wgConfigProblem(): String? {
        val text = effectiveWgConfig
        if (text.isBlank()) return null
        return runCatching {
            if (isTunnelled) {
                WgConfigTransformer.tunnelled(
                    text,
                    localPort.toIntOrNull() ?: Profile().localPort,
                    "x.y.z",
                    mtu.toIntOrNull() ?: WgConfigTransformer.TUNNELLED_MTU,
                )
            } else {
                WgConfigTransformer.verbatim(text)
            }
        }.exceptionOrNull()?.let(WgConfigTransformer::describe)
    }

    /** Whether routing through wstunnel is even possible, given how many peers there are. */
    val canTunnel: Boolean get() = (wgForm?.configuredPeers ?: 1) <= 1

    /** What the switch shows and what gets saved: the wish, as far as it can be granted. */
    val isTunnelled: Boolean get() = tunnelEnabled && canTunnel

    companion object {
        fun from(profile: Profile) = FormState(
            id = profile.id,
            name = profile.name,
            serverUrl = profile.serverUrl,
            pathPrefix = profile.pathPrefix,
            localBind = profile.localBind,
            localPort = profile.localPort.toString(),
            remoteHost = profile.remoteHost,
            remotePort = profile.remotePort.toString(),
            proto = profile.proto,
            udpTimeoutSec = profile.udpTimeoutSec.toString(),
            tlsVerify = profile.tlsVerify,
            sniOverride = profile.sniOverride,
            httpProxy = profile.httpProxy,
            connectionRetryMaxBackoffSec = profile.connectionRetryMaxBackoffSec.toString(),
            websocketPingFrequencySec = profile.websocketPingFrequencySec.toString(),
            rustLog = profile.rustLog,
            wgConfig = profile.wgConfigOriginal,
            wgForm = WgConfigForm.from(profile.wgConfigOriginal),
            wgFormEdited = false,
            mtu = profile.mtu.toString(),
            tunnelEnabled = profile.tunnelEnabled,
        )
    }
}
