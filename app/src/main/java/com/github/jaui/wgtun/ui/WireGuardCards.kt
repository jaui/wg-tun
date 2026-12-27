package com.github.jaui.wgtun.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.ContentCopy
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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import com.github.jaui.wgtun.data.ConfigExporter
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.WgConfigForm
import com.github.jaui.wgtun.data.WgPeerForm
import com.github.jaui.wgtun.tunnel.PeerStatistics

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
        if (form.includedApplications.isNotBlank()) {
            ReadOnlyField("Only for these applications", form.includedApplications)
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
                    // Without a keepalive WireGuard only calls once there is something to send.
                    text = age ?: if (statistics.txBytes == 0L) "never — nothing was sent to this peer yet"
                    else "never — nothing is getting through to this peer",
                    style = MaterialTheme.typography.bodyMedium,
                    // Amber rather than red for a stale handshake: the tunnel may simply have
                    // been idle, and calling that an error would cry wolf.
                    color = when {
                        age == null && statistics.txBytes == 0L -> MaterialTheme.colorScheme.outline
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

/**
 * The whole configuration as text, collapsed, on the detail screen.
 *
 * Deliberately the *export* text rather than the stored `.conf`: it is what a QR code or a shared
 * file would contain, wstunnel comment block and all. That makes the format visible instead of
 * something the user has to take on trust — and it is the fastest way to check what a profile
 * will actually hand to somebody.
 *
 * Behind a reveal because it carries the private key, and with the same reasoning as the editor's
 * raw field: hidden until asked for, never in the saved-instance state.
 *
 * @param unlocked whether the user has confirmed that the device is theirs. An export asks for
 *        that, and this is the same file with fewer taps.
 */
@Composable
internal fun RawConfigDetailCard(
    profile: Profile,
    unlocked: Boolean,
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reveal = rememberReveal(unlocked, onUnlock)
    val revealed = reveal.isRevealed
    val context = LocalContext.current
    val text = remember(profile) { ConfigExporter.toConfText(profile) }

    SectionCard(
        title = "Configuration",
        modifier = modifier,
        action = {
            if (revealed) {
                IconButton(onClick = { context.copySecret(profile.name, text) }) { Icon(Icons.Default.ContentCopy, contentDescription = "Copy configuration") }
            }
        },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (revealed) {
                    "Exactly what an export or a QR code would contain."
                } else {
                    "${text.trim().lines().size} lines, including the private key."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = reveal::toggle,
                modifier = Modifier.testTag(TAG_DETAIL_CONFIG_REVEAL),
            ) {
                Icon(
                    if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = null,
                )
                Spacer(Modifier.width(8.dp))
                Text(if (revealed) "Hide" else "Show")
            }
        }

        if (revealed) {
            Text(
                text = text,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                    .padding(8.dp)
                    .testTag(TAG_DETAIL_CONFIG),
            )
        }
    }
}

/** Whether one card shows its secret, on a screen that may still be locked. */
private class Reveal(
    private val state: MutableState<Boolean>,
    private val unlocked: Boolean,
    private val onUnlock: () -> Unit,
) {

    val isRevealed: Boolean get() = state.value && unlocked

    /** Asks for the lock to be opened if it has to be; the secret then appears by itself. */
    fun toggle() {
        val show = !isRevealed
        state.value = show
        if (show && !unlocked) onUnlock()
    }
}

/** Also keeps the secret out of screenshots for as long as it is shown. */
@Composable
private fun rememberReveal(unlocked: Boolean, onUnlock: () -> Unit): Reveal {
    // Saved, because unlocking can recreate the activity. It is the wish to see it, no more.
    val state = rememberSaveable { mutableStateOf(false) }
    val reveal = Reveal(state, unlocked, onUnlock)
    if (reveal.isRevealed) SecureWindow()
    return reveal
}

// -- editor -----------------------------------------------------------------------------

@Composable
internal fun InterfaceEditorCard(
    form: FormState,
    onChange: (FormState) -> Unit,
    unlocked: Boolean,
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val wg = form.wgForm
    val reveal = rememberReveal(unlocked, onUnlock)
    val revealKey = reveal.isRevealed

    SectionCard("Interface", modifier) {
        TextField(
            value = form.name,
            onValueChange = { onChange(form.copy(name = it)) },
            label = "Profile name",
            // Feedback, not a second input. The interface name is `sanitiseName(profile name)`,
            // and a field of its own carried no decision the profile name had not already made —
            // it was only ever read as a duplicate of it. Saying what it will be keeps the
            // derivation visible without asking anybody to keep two things in step.
            supportingText = if (form.name.isBlank()) {
                "Also names the VPN tunnel in Android's settings."
            } else {
                "The VPN tunnel will be called \"${form.tunnelName}\"."
            },
            trim = false,
            modifier = Modifier.testTag(TAG_PROFILE_NAME),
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
            GuardedClipboard(Copying.MARKED) {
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
                        IconButton(onClick = reveal::toggle) {
                            Icon(
                                if (revealKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (revealKey) "Hide key" else "Show key",
                            )
                        }
                    },
                    modifier = Modifier.weight(1f).testTag(TAG_PRIVATE_KEY),
                )
            }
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
                // Disabled while routing through wstunnel, because WgConfigTransformer drops
                // ListenPort outright -- it would fight the local listener for the same port. An
                // editable field whose value is silently discarded is worse than none.
                enabled = !form.isTunnelled,
                // No placeholder to say "dropped": a placeholder only renders once the label has
                // floated, which for an empty unfocused field is never — and a disabled field
                // cannot be focused. The sentence under the row carries it instead.
                modifier = Modifier.weight(0.3f),
            )
        }
        if (form.isTunnelled) {
            Text(
                "Listen port and MTU are set by the transport: the port would collide with the " +
                    "local wstunnel listener, and the MTU has to match what fits through the " +
                    "tunnel. Both are in the wstunnel card.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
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
                // Same reason: rewriteInterface calls setMtu(profile.mtu), so whatever stands
                // here is overwritten on every start.
                enabled = !form.isTunnelled,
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
            // Not just the value: greyed out, that read as a default which applies by itself.
            placeholder = "e.g. 0.0.0.0/0, ::/0",
            supportingText = "Which traffic goes to this peer. 0.0.0.0/0, ::/0 is all of it.",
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
    unlocked: Boolean,
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reveal = rememberReveal(unlocked, onUnlock)
    val revealed = reveal.isRevealed
    val text = form.effectiveWgConfig

    val problem = remember(text, form.isTunnelled) {
        form.wgConfigProblem()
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
                onClick = reveal::toggle,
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
            GuardedClipboard(Copying.MARKED) {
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
                    // Not that it hides anything here, but a keyboard learns nothing from it: neither
                    // the keys nor what it would take for typing errors in them.
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                    ),
                    minLines = 4,
                    maxLines = 14,
                    modifier = Modifier.fillMaxWidth().testTag(TAG_WG_CONFIG),
                )
            }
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

