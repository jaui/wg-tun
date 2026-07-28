package com.github.jaui.wgtun.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.tunnel.WgConfigTransformer

/**
 * The building blocks of the main screen.
 *
 * They hold no form state: they render a [FormState] and report edits through `onChange`. The
 * state lives in `MainScreen`, so a field cannot quietly disagree with what will be saved, and
 * every card can be rendered in a test with arbitrary input.
 *
 * The one exception is [WireGuardCard]'s reveal toggle, which is view state rather than form
 * state — "show me the private key" must not be saved into a profile.
 */

/**
 * What the tunnel is doing, and what the user still has to do about it.
 *
 * The distinction between [TunnelState.WS_UP] and [TunnelState.WG_UP] is the point of this card:
 * at WS_UP the transport runs but the official WireGuard app still has to be pointed at it, at
 * WG_UP nothing further is needed. A single "connected" would hide that.
 *
 * @param profileName shown next to the state so it is obvious which profile is running
 */
@Composable
internal fun StatusCard(state: TunnelState, error: String?, profileName: String?) {
    val (label, tint) = when (state) {
        TunnelState.IDLE -> "Idle" to MaterialTheme.colorScheme.outline
        TunnelState.STARTING -> "Starting" to MaterialTheme.colorScheme.tertiary
        TunnelState.WS_UP -> "Transport up" to MaterialTheme.colorScheme.primary
        TunnelState.WG_UP -> "Connected" to MaterialTheme.colorScheme.primary
        TunnelState.DEGRADED -> "Reconnecting" to MaterialTheme.colorScheme.error
        TunnelState.STOPPING -> "Stopping" to MaterialTheme.colorScheme.tertiary
        TunnelState.FAILED -> "Failed" to MaterialTheme.colorScheme.error
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AssistChip(
                    onClick = {},
                    label = { Text(label) },
                    colors = AssistChipDefaults.assistChipColors(labelColor = tint),
                )
                if (state.isBusy || state == TunnelState.DEGRADED) {
                    Spacer(Modifier.width(12.dp))
                    CircularProgressIndicator(Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                }
                if (profileName != null) {
                    Spacer(Modifier.width(12.dp))
                    Text(profileName, style = MaterialTheme.typography.labelLarge)
                }
            }
            Text(
                text = when (state) {
                    TunnelState.WS_UP ->
                        "Transport only - no WireGuard config set. Point the official " +
                            "WireGuard app's Endpoint at 127.0.0.1 and set MTU 1280."
                    TunnelState.WG_UP ->
                        "WireGuard is running inside this app, through wstunnel."
                    TunnelState.DEGRADED ->
                        "wstunnel died and is being restarted with backoff. WireGuard is left " +
                            "up on purpose — it resumes once the transport is back."
                    else ->
                        "Import a WireGuard config below to run the whole connection from this " +
                            "app, or leave it empty to act as transport for the official app."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (error != null) {
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/**
 * Everything wstunnel is started with: where to connect, what to forward, how to recover.
 *
 * @param enabled false while the tunnel is up — changing the transport under a running
 *        connection would be applied only on the next start, which is worse than not offering it
 */
@Composable
internal fun ServerCard(form: FormState, enabled: Boolean, onChange: (FormState) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Server", style = MaterialTheme.typography.titleMedium)

            OutlinedTextField(
                value = form.serverUrl,
                onValueChange = { onChange(form.copy(serverUrl = it.trim())) },
                label = { Text("Server URL") },
                placeholder = { Text("wss://example.org:443") },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().testTag(TAG_SERVER_URL),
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
                // Password keyboard type as well as the masking: it keeps the secret out of
                // the keyboard's suggestion and autocorrect dictionaries.
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().testTag(TAG_PATH_PREFIX),
            )

            SwitchRow(
                title = "Verify TLS certificate",
                // "wss://" reads as secure but only means encrypted here, so say what is and is
                // not protected rather than leaving the user to assume.
                subtitle = "Off by default, like wstunnel itself. WireGuard inside the tunnel " +
                    "still authenticates end to end. Turn this on only if the server's " +
                    "certificate validates — otherwise the connection never completes.",
                checked = form.tlsVerify,
                enabled = enabled,
                onCheckedChange = { onChange(form.copy(tlsVerify = it)) },
                tag = TAG_TLS_VERIFY,
            )

            OutlinedTextField(
                value = form.sniOverride,
                onValueChange = { onChange(form.copy(sniOverride = it.trim())) },
                label = { Text("TLS SNI override (optional)") },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = form.httpProxy,
                onValueChange = { onChange(form.copy(httpProxy = it.trim())) },
                label = { Text("HTTP proxy (optional)") },
                placeholder = { Text("user:pass@host:port") },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()
            Text("Forwarding", style = MaterialTheme.typography.titleMedium)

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
            OutlinedTextField(
                value = form.localBind,
                onValueChange = { onChange(form.copy(localBind = it.trim())) },
                label = { Text("Local bind address") },
                supportingText = { Text("127.0.0.1 keeps other devices off the tunnel.") },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = form.remoteHost,
                onValueChange = { onChange(form.copy(remoteHost = it.trim())) },
                label = { Text("Remote host (as seen by the server)") },
                supportingText = {
                    Text("Usually 127.0.0.1 -- the server runs with --restrict-to localhost:51820.")
                },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().testTag(TAG_REMOTE_HOST),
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
            Text("Resilience", style = MaterialTheme.typography.titleMedium)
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
}

/**
 * The WireGuard side: import a config, decide whether it goes through wstunnel, set the MTU.
 *
 * The config is validated on every keystroke rather than on Start. A config that only turns out
 * to be broken after the transport is already up is a much worse place to find out.
 *
 * @param onImport opens the document picker; the import itself happens in `MainScreen`, which
 *        owns the `ContentResolver` and the resulting dialog
 * @param importError surfaced here because the import is triggered from this card
 */
@Composable
internal fun WireGuardCard(
    form: FormState,
    enabled: Boolean,
    onChange: (FormState) -> Unit,
    onImport: () -> Unit = {},
    importError: String? = null,
) {
    /**
     * Which config text the user asked to see, rather than a plain "is it open" flag.
     *
     * An import or a profile switch replaces [FormState.wgConfig] from outside this card, and
     * comparing against the revealed text collapses it again on its own — a boolean would have
     * to be reset at every one of the six places that assign a new form, and the one that got
     * forgotten would put a private key on screen.
     *
     * Deliberately not `rememberSaveable`: that would write the key into the saved-instance
     * Bundle, and a rotation is a fine moment to hide it again.
     */
    var revealedConfig by remember { mutableStateOf<String?>(null) }
    val revealed = revealedConfig == form.wgConfig

    val problem = remember(form.wgConfig, form.mtu, form.localPort) {
        if (form.wgConfig.isBlank()) null
        else runCatching {
            WgConfigTransformer.tunnelled(
                form.wgConfig,
                form.localPort.toIntOrNull() ?: 51820,
                "x.y.z",
                form.mtu.toIntOrNull() ?: WgConfigTransformer.TUNNELLED_MTU,
            )
        }.exceptionOrNull()?.message
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "WireGuard",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                NumberField(
                    value = form.mtu,
                    onValueChange = { onChange(form.copy(mtu = it)) },
                    label = "MTU",
                    enabled = enabled,
                    modifier = Modifier.width(120.dp).testTag(TAG_MTU),
                )
            }

            SwitchRow(
                title = "Route through wstunnel",
                subtitle = if (form.tunnelEnabled) {
                    "Endpoint, MTU, keepalive and the excluded package are rewritten on start."
                } else {
                    "Direct: the config is used exactly as imported, wstunnel is not started."
                },
                checked = form.tunnelEnabled,
                enabled = enabled,
                onCheckedChange = { onChange(form.copy(tunnelEnabled = it)) },
                tag = TAG_TUNNEL_ENABLED,
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onImport,
                    enabled = enabled,
                    modifier = Modifier.testTag(TAG_IMPORT),
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Import .zip / .conf")
                }
                if (form.wgConfig.isNotBlank()) {
                    Text(
                        form.tunnelName,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.testTag(TAG_TUNNEL_NAME),
                    )
                }
            }

            if (importError != null) {
                Text(
                    importError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = when {
                        revealed -> "WireGuard config (optional)"
                        problem != null -> problem
                        form.wgConfig.isBlank() -> "No config: acting as transport only."
                        else -> "Config stored (${form.wgConfig.trim().lines().size} lines). " +
                            "The private key stays hidden until you ask for it."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (!revealed && problem != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        LocalContentColor.current
                    },
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { revealedConfig = if (revealed) null else form.wgConfig },
                    enabled = enabled,
                    modifier = Modifier.testTag(TAG_WG_CONFIG_REVEAL),
                ) {
                    Icon(
                        if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = null,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            revealed -> "Hide"
                            form.wgConfig.isBlank() -> "Edit"
                            else -> "Show"
                        }
                    )
                }
            }

            if (revealed) {
                OutlinedTextField(
                    value = form.wgConfig,
                    onValueChange = {
                        // Keep the reveal pinned to what is being typed, or the field would
                        // collapse under the user on the first keystroke.
                        revealedConfig = it
                        onChange(form.copy(wgConfig = it))
                    },
                    label = { Text("WireGuard config (optional)") },
                    placeholder = { Text("[Interface]\nPrivateKey = ...\nAddress = ...") },
                    enabled = enabled,
                    isError = problem != null,
                    supportingText = {
                        when {
                            problem != null -> Text(problem)
                            form.wgConfig.isBlank() -> Text("Empty: act as transport only.")
                            else -> Text("Looks valid.")
                        }
                    },
                    textStyle = LocalTextStyle.current.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    ),
                    minLines = 4,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth().testTag(TAG_WG_CONFIG),
                )
            }
        }
    }
}

/** A labelled switch with room for the reasoning, which several of these settings need. */
@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.testTag(tag),
        )
    }
}

/**
 * Digits-only text field.
 *
 * Filtering the input rather than validating it afterwards matters: these values are parsed with
 * `toIntOrNull`, so a stray letter would not be rejected — it would silently become 0, and a
 * port of 0 fails in a way that points nowhere near the typo.
 */
@Composable
private fun NumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { input -> onValueChange(input.filter { it.isDigit() }) },
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}
