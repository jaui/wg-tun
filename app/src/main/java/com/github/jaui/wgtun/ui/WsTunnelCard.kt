package com.github.jaui.wgtun.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.github.jaui.wgtun.data.LogRedactor
import com.github.jaui.wgtun.data.Profile

/**
 * The wstunnel section — wg-tun's own, with no counterpart in the official app.
 *
 * It sits alongside `[Interface]` and `[Peer]` in both the detail view and the editor because
 * that is what it is: a third section of the configuration, carried through exports as a comment
 * block (see [com.github.jaui.wgtun.data.WsTunnelConf]).
 */

/**
 * Read-only view for the detail screen.
 *
 * Always rendered, dimmed when the transport is off rather than hidden. Hiding it made the
 * settings look deleted: somebody who had filled in a server URL and then switched the transport
 * off had no way to see that the values were still there, short of switching it back on.
 */
@Composable
internal fun WsTunnelDetailCard(profile: Profile, modifier: Modifier = Modifier) {
    SectionCard("wstunnel", modifier) {
        if (!profile.tunnelEnabled) {
            TransportOffNotice(
                "Tunnel off — WireGuard connects straight to its own endpoint. These settings " +
                    "are kept but not used."
            )
        }

        Dimmed(profile.tunnelEnabled) {
            // Without a user name and password in it. Copying it does not hand them out either:
            // like the path prefix they only leave the app in an export, which has to be confirmed.
            ReadOnlyField(
                "Server",
                LogRedactor.withoutUserInfo(profile.serverUrl).ifBlank { "not set" },
            )

            if (profile.pathPrefix.isNotBlank()) {
                // Never shown, not even behind a reveal: this is a shared secret whose only use
                // is being sent to the server, and the export path is where it belongs.
                ReadOnlyField(
                    "Path prefix",
                    "•".repeat(profile.pathPrefix.length.coerceAtMost(24)),
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                ReadOnlyField("Protocol", profile.proto.name, Modifier.weight(1f))
                ReadOnlyField(
                    "Verify TLS",
                    when {
                        profile.isUnencrypted -> "no TLS (ws://)"
                        profile.tlsVerify -> "yes"
                        else -> "no"
                    },
                    Modifier.weight(1f),
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                ReadOnlyField(
                    "Local listener",
                    "${profile.localBind}:${profile.localPort}",
                    Modifier.weight(1f),
                )
                ReadOnlyField(
                    "Forwards to",
                    "${profile.remoteHost}:${profile.remotePort}",
                    Modifier.weight(1f),
                )
            }

            if (profile.sniOverride.isNotBlank()) {
                ReadOnlyField("SNI override", profile.sniOverride)
            }
            if (profile.httpProxy.isNotBlank()) ReadOnlyField("HTTP proxy", "configured")

            Row(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                ReadOnlyField(
                    "Max backoff",
                    "${profile.connectionRetryMaxBackoffSec} s",
                    Modifier.weight(1f),
                )
                ReadOnlyField(
                    "WS ping",
                    "${profile.websocketPingFrequencySec} s",
                    Modifier.weight(1f),
                )
            }
            ReadOnlyField("RUST_LOG", profile.rustLog)
            // Here rather than in the Interface card because this is the one that applies: the
            // config's own MTU is overwritten with it on every start.
            ReadOnlyField("MTU (tunnelled)", "${profile.mtu}")
        }
    }
}

/**
 * Dims [content] when the transport is off, without disabling it.
 *
 * The values stay selectable and copyable — they are still the profile's configuration, they are
 * simply not in play. Material's own disabled alpha, so a switched-off card reads the same as a
 * switched-off field in the editor next to it.
 */
@Composable
private fun Dimmed(active: Boolean, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.alpha(if (active) 1f else DISABLED_ALPHA),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) { content() }
}

/** The one line that says why everything below it is greyed out. */
@Composable
private fun TransportOffNotice(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.tertiary,
    )
}

/**
 * A secret that is typed in once and never shown.
 *
 * The keyboard type as well as the masking: it keeps the secret out of the keyboard's suggestion
 * and autocorrect dictionaries.
 */
@Composable
private fun SecretField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    supportingText: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(it.trim()) },
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        supportingText = { Text(supportingText) },
        singleLine = true,
        enabled = enabled,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = modifier.fillMaxWidth(),
    )
}

/** Shows `wss://user:password@host` with dots in front of the `@`. The rest is no secret. */
internal object UserInfoMask : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val userInfo = LogRedactor.userInfoOf(text.text) ?: return TransformedText(text, OffsetMapping.Identity)
        val masked = text.text.replaceFirst("$userInfo@", "•".repeat(userInfo.length) + "@")
        return TransformedText(AnnotatedString(masked), OffsetMapping.Identity)
    }
}

/** Material 3's disabled content alpha. */
private const val DISABLED_ALPHA = 0.38f

/**
 * Everything wstunnel is started with: where to connect, what to forward, how to recover.
 *
 * The switch comes first; everything below it stays on screen when it is off, greyed out. Hiding
 * it would be tidier and was wrong: a server URL and a path prefix that vanish look deleted, and
 * the only way to check they survived would be to switch the transport back on.
 *
 * @param enabled false locks every field. The editor keeps them open even while the tunnel is up,
 *        and offers to restart it after saving instead.
 */
@Composable
internal fun WsTunnelEditorCard(
    form: FormState,
    enabled: Boolean,
    onChange: (FormState) -> Unit,
    modifier: Modifier = Modifier,
) {
    // The switch itself stays live even when the fields under it do not -- it is the way back.
    val fieldsEnabled = enabled && form.isTunnelled

    SectionCard("wstunnel", modifier) {
        SwitchRow(
            title = "Route through wstunnel",
            subtitle = when {
                !form.canTunnel ->
                    "Not possible with ${form.wgForm?.configuredPeers} peers — the forwarder " +
                        "points a single endpoint at the local listener. Remove peers to enable."
                form.tunnelEnabled ->
                    "Endpoint, MTU, keepalive and the excluded package are rewritten on start."
                else ->
                    "Direct: WireGuard connects to its own endpoint and wstunnel is not started. " +
                        "The config is used exactly as written."
            },
            checked = form.isTunnelled,
            // Locked off rather than silently failing at start time, which is where
            // WgConfigTransformer's own guard would otherwise catch it.
            enabled = enabled && form.canTunnel,
            onCheckedChange = { onChange(form.copy(tunnelEnabled = it)) },
            tag = TAG_TUNNEL_ENABLED,
        )

        if (!fieldsEnabled && enabled) {
            TransportOffNotice(
                "Tunnel off — WireGuard connects straight to its own endpoint. The settings " +
                    "below are kept and will be used again when you switch it back on."
            )
        }

        // The dots of the mask are no protection if the text behind them can be copied.
        val hasSecret = LogRedactor.mayHaveUserInfo(form.serverUrl)
        GuardedClipboard(if (hasSecret) Copying.NONE else Copying.FREE) {
            OutlinedTextField(
                value = form.serverUrl,
                onValueChange = { onChange(form.copy(serverUrl = it.trim())) },
                label = { Text("Server URL") },
                placeholder = { Text("wss://example.org:443") },
                singleLine = true,
                enabled = fieldsEnabled,
                visualTransformation = UserInfoMask,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(TAG_SERVER_URL)
                    .then(if (hasSecret) Modifier.withoutCopying() else Modifier),
            )
        }
        SecretField(
            value = form.pathPrefix,
            onValueChange = { onChange(form.copy(pathPrefix = it)) },
            label = "HTTP upgrade path prefix (optional)",
            supportingText = "Only needed if the server was started with one. A secret: it is " +
                "part of every export and QR code.",
            enabled = fieldsEnabled,
            modifier = Modifier.testTag(TAG_PATH_PREFIX),
        )

        val isUnencrypted = Profile.isUnencrypted(form.serverUrl)
        SwitchRow(
            title = "Verify TLS certificate",
            // "wss://" reads as secure but only means encrypted here, so say what is and is not
            // protected rather than leaving the user to assume.
            subtitle = if (isUnencrypted) {
                "Has no effect: ws:// connects without encryption, so there is no certificate. " +
                    "Anyone in between can read the path prefix and use your server with it. Use " +
                    "wss:// unless this is a network you trust."
            } else {
                "Makes sure this is your server before the path prefix is sent to it. " +
                    "Turn it off only for a server with a self-signed certificate: the tunnel " +
                    "contents stay protected by WireGuard, but anyone in between can then read the " +
                    "path prefix and use your server with it."
            },
            // Only shown as off. What was chosen counts again with wss://.
            checked = form.tlsVerify && !isUnencrypted,
            enabled = fieldsEnabled && !isUnencrypted,
            onCheckedChange = { onChange(form.copy(tlsVerify = it)) },
            tag = TAG_TLS_VERIFY,
        )

        TextField(
            value = form.sniOverride,
            onValueChange = { onChange(form.copy(sniOverride = it)) },
            label = "TLS SNI override (optional)",
            enabled = fieldsEnabled,
        )
        SecretField(
            value = form.httpProxy,
            onValueChange = { onChange(form.copy(httpProxy = it)) },
            label = "HTTP proxy (optional)",
            placeholder = "user:pass@host:port",
            supportingText = "Hidden because it may contain a password.",
            enabled = fieldsEnabled,
            modifier = Modifier.testTag(TAG_HTTP_PROXY),
        )

        HorizontalDivider()
        Text("Tunnelled WireGuard", style = MaterialTheme.typography.titleSmall)

        // This is the MTU that actually applies: rewriteInterface calls setMtu with it on every
        // start, overriding whatever the .conf says. It had a field in the old single-screen UI
        // and lost it in the rewrite -- which left the one number the README calls out as a
        // throughput trade-off with nowhere to set it.
        NumberField(
            value = form.mtu,
            onValueChange = { onChange(form.copy(mtu = it)) },
            label = "MTU",
            enabled = fieldsEnabled,
            supportingText = "1280 matches the server; the extra encapsulation otherwise causes " +
                "UDP fragmentation. Overrides the config's own MTU.",
            modifier = Modifier.fillMaxWidth().testTag(TAG_MTU),
        )

        HorizontalDivider()
        Text("Forwarding", style = MaterialTheme.typography.titleSmall)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Profile.Proto.entries.forEach { proto ->
                FilterChip(
                    selected = form.proto == proto,
                    onClick = { onChange(form.copy(proto = proto)) },
                    enabled = fieldsEnabled,
                    label = { Text(proto.name) },
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NumberField(
                value = form.localPort,
                onValueChange = { onChange(form.copy(localPort = it)) },
                label = "Local port",
                enabled = fieldsEnabled,
                modifier = Modifier.weight(1f).testTag(TAG_LOCAL_PORT),
            )
            NumberField(
                value = form.remotePort,
                onValueChange = { onChange(form.copy(remotePort = it)) },
                label = "Remote port",
                enabled = fieldsEnabled,
                modifier = Modifier.weight(1f).testTag(TAG_REMOTE_PORT),
            )
        }
        TextField(
            value = form.localBind,
            onValueChange = { onChange(form.copy(localBind = it)) },
            label = "Local bind address",
            supportingText = "127.0.0.1 keeps other devices off the tunnel.",
            enabled = fieldsEnabled,
        )
        TextField(
            value = form.remoteHost,
            onValueChange = { onChange(form.copy(remoteHost = it)) },
            label = "Remote host (as seen by the server)",
            supportingText =
                "Usually 127.0.0.1 -- the server runs with --restrict-to localhost:51820.",
            enabled = fieldsEnabled,
            modifier = Modifier.testTag(TAG_REMOTE_HOST),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NumberField(
                value = form.udpTimeoutSec,
                onValueChange = { onChange(form.copy(udpTimeoutSec = it)) },
                label = "UDP timeout (s)",
                enabled = fieldsEnabled && form.proto == Profile.Proto.UDP,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = form.rustLog,
                onValueChange = { onChange(form.copy(rustLog = it.trim())) },
                label = { Text("RUST_LOG") },
                singleLine = true,
                enabled = fieldsEnabled,
                modifier = Modifier.weight(1f),
            )
        }

        HorizontalDivider()
        Text("Resilience", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NumberField(
                value = form.connectionRetryMaxBackoffSec,
                onValueChange = { onChange(form.copy(connectionRetryMaxBackoffSec = it)) },
                label = "Max backoff (s)",
                enabled = fieldsEnabled,
                modifier = Modifier.weight(1f),
            )
            NumberField(
                value = form.websocketPingFrequencySec,
                onValueChange = { onChange(form.copy(websocketPingFrequencySec = it)) },
                label = "WS ping (s)",
                enabled = fieldsEnabled,
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            "Pings keep middleboxes from dropping an idle websocket; the backoff caps " +
                "wstunnel's own reconnect delay.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
