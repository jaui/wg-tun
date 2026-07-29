package com.github.jaui.wgtun.ui

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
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
 * Only rendered for a profile that actually uses wstunnel. A direct profile is meant to look and
 * behave exactly like the official WireGuard app, and a card full of transport settings that are
 * not in play would be the largest thing on the screen with no bearing on anything.
 */
@Composable
internal fun WsTunnelDetailCard(profile: Profile, modifier: Modifier = Modifier) {
    SectionCard("wstunnel", modifier) {
        ReadOnlyField("Server", profile.serverUrl.ifBlank { "not set" })

        if (profile.pathPrefix.isNotBlank()) {
            // Never shown, not even behind a reveal: this is a shared secret whose only use is
            // being sent to the server, and the export path is where it belongs.
            ReadOnlyField("Path prefix", "•".repeat(profile.pathPrefix.length.coerceAtMost(24)))
        }

        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), modifier = Modifier.fillMaxWidth()) {
            ReadOnlyField("Protocol", profile.proto.name, Modifier.weight(1f))
            ReadOnlyField("Verify TLS", if (profile.tlsVerify) "yes" else "no", Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), modifier = Modifier.fillMaxWidth()) {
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

        if (profile.sniOverride.isNotBlank()) ReadOnlyField("SNI override", profile.sniOverride)
        if (profile.httpProxy.isNotBlank()) ReadOnlyField("HTTP proxy", "configured")

        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), modifier = Modifier.fillMaxWidth()) {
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
    }
}

/**
 * Everything wstunnel is started with: where to connect, what to forward, how to recover.
 *
 * The switch comes first and stays visible; everything below it disappears when it is off. That
 * is the whole point of the setting — a direct profile should present the same surface as the
 * official WireGuard app, not that app plus a dozen greyed-out transport fields.
 *
 * @param enabled false while the tunnel is up — changing the transport under a running
 *        connection would be applied only on the next start, which is worse than not offering it
 */
@Composable
internal fun WsTunnelEditorCard(
    form: FormState,
    enabled: Boolean,
    onChange: (FormState) -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionCard("Transport", modifier) {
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
            checked = form.tunnelEnabled && form.canTunnel,
            // Locked off rather than silently failing at start time, which is where
            // WgConfigTransformer's own guard would otherwise catch it.
            enabled = enabled && form.canTunnel,
            onCheckedChange = { onChange(form.copy(tunnelEnabled = it)) },
            tag = TAG_TUNNEL_ENABLED,
        )

        if (!form.tunnelEnabled || !form.canTunnel) return@SectionCard

        TextField(
            value = form.serverUrl,
            onValueChange = { onChange(form.copy(serverUrl = it)) },
            label = "Server URL",
            placeholder = "wss://example.org:443",
            enabled = enabled,
            modifier = Modifier.testTag(TAG_SERVER_URL),
        )
        OutlinedTextField(
            value = form.pathPrefix,
            onValueChange = { onChange(form.copy(pathPrefix = it.trim())) },
            label = { Text("HTTP upgrade path prefix (optional)") },
            supportingText = {
                Text("Only needed if the server was started with one. Stays on this device.")
            },
            singleLine = true,
            enabled = enabled,
            visualTransformation = PasswordVisualTransformation(),
            // Password keyboard type as well as the masking: it keeps the secret out of the
            // keyboard's suggestion and autocorrect dictionaries.
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth().testTag(TAG_PATH_PREFIX),
        )

        SwitchRow(
            title = "Verify TLS certificate",
            // "wss://" reads as secure but only means encrypted here, so say what is and is not
            // protected rather than leaving the user to assume.
            subtitle = "Off by default, like wstunnel itself. WireGuard inside the tunnel still " +
                "authenticates end to end. Turn this on only if the server's certificate " +
                "validates — otherwise the connection never completes.",
            checked = form.tlsVerify,
            enabled = enabled,
            onCheckedChange = { onChange(form.copy(tlsVerify = it)) },
            tag = TAG_TLS_VERIFY,
        )

        TextField(
            value = form.sniOverride,
            onValueChange = { onChange(form.copy(sniOverride = it)) },
            label = "TLS SNI override (optional)",
            enabled = enabled,
        )
        TextField(
            value = form.httpProxy,
            onValueChange = { onChange(form.copy(httpProxy = it)) },
            label = "HTTP proxy (optional)",
            placeholder = "user:pass@host:port",
            enabled = enabled,
        )

        HorizontalDivider()
        Text("Forwarding", style = MaterialTheme.typography.titleSmall)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Profile.Proto.entries.forEach { proto ->
                FilterChip(
                    selected = form.proto == proto,
                    onClick = { onChange(form.copy(proto = proto)) },
                    enabled = enabled,
                    label = { Text(proto.name) },
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NumberField(
                value = form.localPort,
                onValueChange = { onChange(form.copy(localPort = it)) },
                label = "Local port",
                enabled = enabled,
                modifier = Modifier.weight(1f).testTag(TAG_LOCAL_PORT),
            )
            NumberField(
                value = form.remotePort,
                onValueChange = { onChange(form.copy(remotePort = it)) },
                label = "Remote port",
                enabled = enabled,
                modifier = Modifier.weight(1f).testTag(TAG_REMOTE_PORT),
            )
        }
        TextField(
            value = form.localBind,
            onValueChange = { onChange(form.copy(localBind = it)) },
            label = "Local bind address",
            supportingText = "127.0.0.1 keeps other devices off the tunnel.",
            enabled = enabled,
        )
        TextField(
            value = form.remoteHost,
            onValueChange = { onChange(form.copy(remoteHost = it)) },
            label = "Remote host (as seen by the server)",
            supportingText =
                "Usually 127.0.0.1 -- the server runs with --restrict-to localhost:51820.",
            enabled = enabled,
            modifier = Modifier.testTag(TAG_REMOTE_HOST),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NumberField(
                value = form.udpTimeoutSec,
                onValueChange = { onChange(form.copy(udpTimeoutSec = it)) },
                label = "UDP timeout (s)",
                enabled = enabled && form.proto == Profile.Proto.UDP,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = form.rustLog,
                onValueChange = { onChange(form.copy(rustLog = it.trim())) },
                label = { Text("RUST_LOG") },
                singleLine = true,
                enabled = enabled,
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
                enabled = enabled,
                modifier = Modifier.weight(1f),
            )
            NumberField(
                value = form.websocketPingFrequencySec,
                onValueChange = { onChange(form.copy(websocketPingFrequencySec = it)) },
                label = "WS ping (s)",
                enabled = enabled,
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
