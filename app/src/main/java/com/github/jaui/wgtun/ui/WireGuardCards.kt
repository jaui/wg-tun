package com.github.jaui.wgtun.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import com.github.jaui.wgtun.data.WgConfigForm
import com.github.jaui.wgtun.data.WgPeerForm
import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.github.jaui.wgtun.tunnel.WgTunnel

/**
 * The `[Interface]` and `[Peer]` sections, in a read-only and an editable flavour each.
 *
 * Laid out after the official app's `tunnel_detail_fragment` and `tunnel_editor_fragment`: the
 * interface first with its own on/off switch in the header, then one card per peer.
 */

// -- detail -----------------------------------------------------------------------------

/**
 * The interface as parsed from the stored `.conf`.
 *
 * @param form null when the config does not parse, in which case the card says so instead of
 *        pretending the fields are empty — the raw text is still there and still exportable.
 */
@Composable
internal fun InterfaceDetailCard(
    name: String,
    form: WgConfigForm?,
    tunnelName: String,
    tunnelled: Boolean,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchEnabled: Boolean,
    modifier: Modifier = Modifier,
    switchTag: String = "",
) {
    SectionCard(
        title = "Interface",
        modifier = modifier,
        action = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = switchEnabled,
                modifier = Modifier.testTag(switchTag),
            )
        },
    ) {
        ReadOnlyField("Name", name)
        ReadOnlyField("Tunnel name", tunnelName)
        // The one place a direct profile still mentions wstunnel. Without it, "why is there no
        // transport card on this profile" has no answer anywhere on the screen.
        ReadOnlyField("Transport", if (tunnelled) "wstunnel" else "direct")

        if (form == null) {
            Text(
                "The stored config could not be parsed. It is kept verbatim and can still be " +
                    "exported — open the editor to see the raw text.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            return@SectionCard
        }

        form.publicKey?.let { ReadOnlyField("Public key", it, monospace = true) }
        if (form.addresses.isNotBlank()) ReadOnlyField("Addresses", form.addresses)
        if (form.dnsServers.isNotBlank()) ReadOnlyField("DNS servers", form.dnsServers)

        if (form.listenPort.isNotBlank() || form.mtu.isNotBlank()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (form.listenPort.isNotBlank()) {
                    ReadOnlyField("Listen port", form.listenPort, Modifier.weight(1f))
                }
                if (form.mtu.isNotBlank()) ReadOnlyField("MTU", form.mtu, Modifier.weight(1f))
            }
        }
        if (form.excludedApplications.isNotBlank()) {
            ReadOnlyField("Excluded applications", form.excludedApplications)
        }
    }
}

/**
 * @param statistics live counters for this peer, or null when the tunnel is not up. The whole
 *        reason the detail screen is worth opening on a running tunnel: an interface can be "up"
 *        and carrying nothing, and only the handshake time distinguishes the two.
 */
@Composable
internal fun PeerDetailCard(
    peer: WgPeerForm,
    statistics: PeerStatistics? = null,
    modifier: Modifier = Modifier,
) {
    SectionCard("Peer", modifier) {
        if (statistics != null) {
            val age = StatisticsFormat.handshakeAge(statistics)
            val live = StatisticsFormat.isRecent(statistics)
            Column {
                Text(
                    "Latest handshake",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = age ?: "never — nothing is getting through to this peer",
                    style = MaterialTheme.typography.bodyMedium,
                    // Amber rather than red for a stale handshake: the tunnel may simply have
                    // been idle, and calling that an error would cry wolf.
                    color = when {
                        age == null -> MaterialTheme.colorScheme.error
                        live -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.tertiary
                    },
                    modifier = Modifier.testTag(TAG_PEER_HANDSHAKE),
                )
            }
            ReadOnlyField(
                label = "Transfer",
                value = StatisticsFormat.transfer(statistics),
                modifier = Modifier.testTag(TAG_PEER_TRANSFER),
            )
        }

        ReadOnlyField("Public key", peer.publicKey, monospace = true)
        // The value itself is never shown: it is a second shared secret, and knowing it exists is
        // all the detail view has any use for.
        if (peer.preSharedKey.isNotBlank()) ReadOnlyField("Pre-shared key", "enabled")
        if (peer.allowedIps.isNotBlank()) ReadOnlyField("Allowed IPs", peer.allowedIps)
        if (peer.endpoint.isNotBlank()) ReadOnlyField("Endpoint", peer.endpoint)
        if (peer.persistentKeepalive.isNotBlank()) {
            ReadOnlyField("Persistent keepalive", "every ${peer.persistentKeepalive} s")
        }
    }
}

// -- editor -----------------------------------------------------------------------------

@Composable
internal fun InterfaceEditorCard(
    form: FormState,
    onChange: (FormState) -> Unit,
    modifier: Modifier = Modifier,
) {
    val wg = form.wgForm
    var revealKey by remember { mutableStateOf(false) }

    SectionCard("Interface", modifier) {
        TextField(
            value = form.name,
            onValueChange = { onChange(form.copy(name = it)) },
            label = "Profile name",
            trim = false,
            modifier = Modifier.testTag(TAG_PROFILE_NAME),
        )
        TextField(
            value = form.tunnelName,
            // Filtered rather than validated: the value becomes the network interface name, and
            // WireGuard's pattern is ASCII only -- a "Büro" typed here fails much later.
            onValueChange = { onChange(form.copy(tunnelName = WgTunnel.sanitiseName(it))) },
            label = "Tunnel name",
            supportingText = "At most 15 characters from a-z, A-Z, 0-9, _=+.-",
            modifier = Modifier.testTag(TAG_TUNNEL_NAME),
        )

        if (wg == null) {
            Text(
                "This config could not be parsed into fields. Edit it as text below — it is kept " +
                    "exactly as it is until you do.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            return@SectionCard
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = wg.privateKey,
                onValueChange = { onChange(form.withWgForm(wg.copy(privateKey = it.trim()))) },
                label = { Text("Private key") },
                singleLine = true,
                visualTransformation =
                    if (revealKey) androidx.compose.ui.text.input.VisualTransformation.None
                    else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { revealKey = !revealKey }) {
                        Icon(
                            if (revealKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (revealKey) "Hide key" else "Show key",
                        )
                    }
                },
                modifier = Modifier.weight(1f).testTag(TAG_PRIVATE_KEY),
            )
            IconButton(
                onClick = {
                    onChange(form.withWgForm(wg.copy(privateKey = WgConfigForm.generatePrivateKey())))
                },
                modifier = Modifier.testTag(TAG_GENERATE_KEY),
            ) {
                Icon(Icons.Default.Autorenew, contentDescription = "Generate a new key pair")
            }
        }

        wg.publicKey?.let { ReadOnlyField("Public key (derived)", it, monospace = true) }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(
                value = wg.addresses,
                onValueChange = { onChange(form.withWgForm(wg.copy(addresses = it))) },
                label = "Addresses",
                modifier = Modifier.weight(0.7f).testTag(TAG_ADDRESSES),
            )
            NumberField(
                value = wg.listenPort,
                onValueChange = { onChange(form.withWgForm(wg.copy(listenPort = it))) },
                label = "Listen port",
                enabled = true,
                modifier = Modifier.weight(0.3f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(
                value = wg.dnsServers,
                onValueChange = { onChange(form.withWgForm(wg.copy(dnsServers = it))) },
                label = "DNS servers",
                modifier = Modifier.weight(0.7f).testTag(TAG_DNS),
            )
            NumberField(
                value = wg.mtu,
                onValueChange = { onChange(form.withWgForm(wg.copy(mtu = it))) },
                label = "MTU",
                enabled = true,
                modifier = Modifier.weight(0.3f),
            )
        }
    }
}

@Composable
internal fun PeerEditorCard(
    peer: WgPeerForm,
    onChange: (WgPeerForm) -> Unit,
    onRemove: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    SectionCard(
        title = "Peer",
        modifier = modifier,
        action = onRemove?.let {
            {
                IconButton(onClick = it) {
                    Icon(Icons.Default.Delete, contentDescription = "Remove peer")
                }
            }
        },
    ) {
        TextField(
            value = peer.publicKey,
            onValueChange = { onChange(peer.copy(publicKey = it)) },
            label = "Public key",
            modifier = Modifier.testTag(TAG_PEER_PUBLIC_KEY),
        )
        OutlinedTextField(
            value = peer.preSharedKey,
            onValueChange = { onChange(peer.copy(preSharedKey = it.trim())) },
            label = { Text("Pre-shared key (optional)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        TextField(
            value = peer.allowedIps,
            onValueChange = { onChange(peer.copy(allowedIps = it)) },
            label = "Allowed IPs",
            placeholder = "0.0.0.0/0, ::/0",
            modifier = Modifier.testTag(TAG_PEER_ALLOWED_IPS),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(
                value = peer.endpoint,
                onValueChange = { onChange(peer.copy(endpoint = it)) },
                label = "Endpoint",
                supportingText = "Rewritten to the local listener on start.",
                modifier = Modifier.weight(0.7f).testTag(TAG_PEER_ENDPOINT),
            )
            NumberField(
                value = peer.persistentKeepalive,
                onValueChange = { onChange(peer.copy(persistentKeepalive = it)) },
                label = "Keepalive",
                enabled = true,
                modifier = Modifier.weight(0.3f),
            )
        }
    }
}

/**
 * The raw `.conf`, collapsed.
 *
 * The official app has no such field, and wg-tun needs one: configs here arrive as somebody
 * else's export, and an escape hatch that shows exactly what will be sent to WireGuard is worth
 * more than a form that quietly normalised something.
 */
@Composable
internal fun RawConfigCard(
    form: FormState,
    onChange: (FormState) -> Unit,
    modifier: Modifier = Modifier,
) {
    var revealed by remember { mutableStateOf(false) }
    val text = form.effectiveWgConfig

    val problem = remember(text, form.mtu, form.localPort) {
        if (text.isBlank()) null
        else runCatching {
            WgConfigTransformer.tunnelled(
                text,
                form.localPort.toIntOrNull() ?: 51820,
                "x.y.z",
                form.mtu.toIntOrNull() ?: WgConfigTransformer.TUNNELLED_MTU,
            )
        }.exceptionOrNull()?.message
    }

    SectionCard("Raw configuration", modifier) {
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = when {
                    problem != null -> problem
                    text.isBlank() -> "No config: this profile acts as transport only."
                    else -> "${text.trim().lines().size} lines. The private key stays hidden " +
                        "until you ask for it."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (problem != null) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.outline,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { revealed = !revealed },
                modifier = Modifier.testTag(TAG_RAW_CONFIG_REVEAL),
            ) {
                Icon(
                    if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = null,
                )
                Spacer(Modifier.width(8.dp))
                Text(if (revealed) "Hide" else if (text.isBlank()) "Edit" else "Show")
            }
        }

        if (revealed) {
            OutlinedTextField(
                value = text,
                onValueChange = { onChange(form.withRawConfig(it)) },
                label = { Text("WireGuard config") },
                placeholder = { Text("[Interface]\nPrivateKey = ...\nAddress = ...") },
                isError = problem != null,
                supportingText = {
                    when {
                        problem != null -> Text(problem)
                        form.wgForm == null -> Text("Not parseable into fields; kept as written.")
                        text.isBlank() -> Text("Empty: act as transport only.")
                        else -> Text("Looks valid.")
                    }
                },
                textStyle = LocalTextStyle.current.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                ),
                minLines = 4,
                maxLines = 14,
                modifier = Modifier.fillMaxWidth().testTag(TAG_WG_CONFIG),
            )
        }
    }
}

/** Adds a peer card's worth of empty fields. */
@Composable
internal fun AddPeerButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(onClick = onClick, modifier = modifier.testTag(TAG_ADD_PEER)) {
        Text("Add peer")
    }
}

