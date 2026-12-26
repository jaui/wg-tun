package com.github.jaui.wgtun.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.WgConfigForm
import com.github.jaui.wgtun.tunnel.PeerStatistics
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.ui.InterfaceDetailCard
import com.github.jaui.wgtun.ui.PeerDetailCard
import com.github.jaui.wgtun.ui.RawConfigDetailCard
import com.github.jaui.wgtun.ui.TAG_DETAIL_DELETE
import com.github.jaui.wgtun.ui.TAG_DETAIL_EDIT
import com.github.jaui.wgtun.ui.TAG_DETAIL_EXPORT
import com.github.jaui.wgtun.ui.TAG_DETAIL_QR
import com.github.jaui.wgtun.ui.TAG_DETAIL_STATUS
import com.github.jaui.wgtun.ui.WsTunnelDetailCard
import com.github.jaui.wgtun.ui.tagTunnelSwitch
import com.github.jaui.wgtun.ui.tunnelStatus

/**
 * One profile, read only, laid out like the official app's `tunnel_detail_fragment`: the
 * interface card with the on/off switch in its header, then the peers.
 *
 * Between them sits the card that has no counterpart there — wstunnel. It is a third section of
 * the configuration, and the detail view is where somebody checks what a profile will actually do.
 *
 * @param isBusy whether any tunnel is starting or stopping, which rules out switching this one
 * @param state of this profile's tunnel, so [TunnelState.IDLE] if another one is running
 * @param lastError why it is in that state, if there is something to say
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TunnelDetailScreen(
    profile: Profile,
    isActive: Boolean,
    isBusy: Boolean,
    state: TunnelState,
    lastError: String?,
    statistics: List<PeerStatistics> = emptyList(),
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onSetTunnelState: (Boolean) -> Unit,
    onShowQrCode: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    secretsUnlocked: Boolean,
    onUnlockSecrets: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    // Parsed once per config rather than per recomposition: this walks the whole file.
    val wgForm = remember(profile.wgConfigOriginal) {
        WgConfigForm.from(profile.wgConfigOriginal)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(profile.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = onEdit, modifier = Modifier.testTag(TAG_DETAIL_EDIT)) {
                        Icon(Icons.Default.Edit, contentDescription = "Edit")
                    }
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "More")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Show as QR code") },
                            onClick = {
                                menuOpen = false
                                onShowQrCode()
                            },
                            modifier = Modifier.testTag(TAG_DETAIL_QR),
                        )
                        DropdownMenuItem(
                            text = { Text("Export as .conf") },
                            onClick = {
                                menuOpen = false
                                onExport()
                            },
                            modifier = Modifier.testTag(TAG_DETAIL_EXPORT),
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            onClick = {
                                menuOpen = false
                                confirmDelete = true
                            },
                            modifier = Modifier.testTag(TAG_DETAIL_DELETE),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            tunnelStatus(state, lastError)?.let { status ->
                Text(
                    status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (lastError != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.testTag(TAG_DETAIL_STATUS),
                )
            }

            InterfaceDetailCard(
                name = profile.name,
                form = wgForm,
                checked = isActive,
                onCheckedChange = onSetTunnelState,
                switchEnabled = !isBusy,
                switchTag = tagTunnelSwitch(profile.id),
            )

            // Always shown, dimmed when the transport is off: the settings are still the
            // profile's, and a card that disappears reads as one that was deleted.
            WsTunnelDetailCard(profile)

            wgForm?.peers?.filter { it.publicKey.isNotBlank() }?.forEach { peer ->
                // Matched by public key rather than by position: the backend reports peers in
                // whatever order it happens to hold them, which is not the config's.
                PeerDetailCard(
                    peer = peer,
                    statistics = statistics.firstOrNull { it.publicKey == peer.publicKey },
                )
            }

            if (!profile.managesWireGuard) {
                Text(
                    "No WireGuard config: this profile only provides the transport. Point the " +
                        "official WireGuard app at ${profile.localBind}:${profile.localPort} " +
                        "and set MTU 1280.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }

            // Last, because it repeats everything above it as text -- but present, because the
            // cards above are an interpretation and this is the thing itself.
            RawConfigDetailCard(profile, secretsUnlocked, onUnlockSecrets)
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete \"${profile.name}\"?") },
            text = { Text("The configuration is removed from this device. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }
}
