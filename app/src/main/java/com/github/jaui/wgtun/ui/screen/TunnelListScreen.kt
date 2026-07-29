package com.github.jaui.wgtun.ui.screen

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.jaui.wgtun.R
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.ui.TAG_ADD_FAB
import com.github.jaui.wgtun.ui.TAG_DELETE_SELECTED
import com.github.jaui.wgtun.ui.TAG_EMPTY_STATE
import com.github.jaui.wgtun.ui.TAG_EXPORT_ALL
import com.github.jaui.wgtun.ui.TAG_EXPORT_SELECTED
import com.github.jaui.wgtun.ui.TAG_OVERFLOW
import com.github.jaui.wgtun.ui.TAG_SELECT_ALL
import com.github.jaui.wgtun.ui.TAG_TUNNEL_LIST
import com.github.jaui.wgtun.ui.tagTunnelRow
import com.github.jaui.wgtun.ui.tagTunnelSwitch

/**
 * The app's front door: every profile, one per row, with a switch.
 *
 * Modelled on the official app's `tunnel_list_fragment` down to the empty state and the
 * scale-away FAB. The one thing it says that WireGuard's does not is *how* the running tunnel is
 * doing: wg-tun has `STARTING`, `WS_UP`, `DEGRADED` and `FAILED` between "off" and "on", and
 * "reconnecting" belongs where the user is looking rather than only in the log.
 *
 * @param activeProfileId which profile the switch applies to. Only one tunnel can run — that is
 *        `GoBackend` tearing down one before starting another, plus Android permitting a single
 *        `VpnService` — so switching one on switches any other off.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun TunnelListScreen(
    profiles: List<Profile>,
    activeProfileId: Long?,
    state: TunnelState,
    lastError: String?,
    selection: Set<Long>,
    onOpen: (Long) -> Unit,
    onToggleSelection: (Long) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDeleteSelected: () -> Unit,
    onExport: (List<Profile>) -> Unit,
    onSetTunnelState: (Profile, Boolean) -> Unit,
    onAdd: () -> Unit,
    onOpenLog: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val selecting = selection.isNotEmpty()
    var confirmDelete by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            if (selecting) {
                SelectionBar(
                    count = selection.size,
                    onClose = onClearSelection,
                    onSelectAll = onSelectAll,
                    onExport = { onExport(profiles.filter { it.id in selection }) },
                    onDelete = { confirmDelete = true },
                )
            } else {
                ListBar(
                    onExportAll = { onExport(profiles) },
                    exportEnabled = profiles.isNotEmpty(),
                    onOpenLog = onOpenLog,
                    onOpenSettings = onOpenSettings,
                )
            }
        },
        floatingActionButton = {
            // Scales away in selection mode, as in the original -- the FAB and the action bar
            // offer contradictory things and should not be on screen together.
            AnimatedVisibility(visible = !selecting, enter = scaleIn(), exit = scaleOut()) {
                FloatingActionButton(
                    onClick = onAdd,
                    modifier = Modifier.testTag(TAG_ADD_FAB),
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Add a tunnel")
                }
            }
        },
    ) { padding ->
        if (profiles.isEmpty()) {
            EmptyState(Modifier.fillMaxSize().padding(padding))
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).testTag(TAG_TUNNEL_LIST),
            // Room for the FAB, so the last row can still be reached and switched.
            contentPadding = PaddingValues(bottom = 88.dp),
        ) {
            items(profiles, key = { it.id }) { profile ->
                val isActive = profile.id == activeProfileId && state.isActive
                TunnelRow(
                    profile = profile,
                    selected = profile.id in selection,
                    checked = isActive,
                    // Busy means a start or stop is already in flight; a second toggle would
                    // queue an intent that contradicts it.
                    switchEnabled = !state.isBusy,
                    statusLine = if (profile.id == activeProfileId) {
                        statusLine(state, lastError)
                    } else {
                        null
                    },
                    onClick = { if (selecting) onToggleSelection(profile.id) else onOpen(profile.id) },
                    onLongClick = { onToggleSelection(profile.id) },
                    onCheckedChange = { onSetTunnelState(profile, it) },
                )
                HorizontalDivider()
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${selection.size} tunnel(s)?") },
            text = { Text("The configurations are removed from this device. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDeleteSelected()
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }
}

/** What a running profile is doing, in the words the status card used to use. */
private fun statusLine(state: TunnelState, lastError: String?): String? = when (state) {
    TunnelState.IDLE -> null
    TunnelState.STARTING -> "Connecting…"
    TunnelState.WS_UP -> "Transport up — waiting for the WireGuard app"
    TunnelState.WG_UP -> "Connected"
    TunnelState.DEGRADED -> "Transport lost, reconnecting…"
    TunnelState.STOPPING -> "Stopping…"
    TunnelState.FAILED -> lastError ?: "Failed"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TunnelRow(
    profile: Profile,
    selected: Boolean,
    checked: Boolean,
    switchEnabled: Boolean,
    statusLine: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surface
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            // The original's 16dp horizontal / 8dp vertical, kept so the rows read the same.
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(tagTunnelRow(profile.id)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                profile.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (statusLine != null) {
                Text(
                    statusLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (!profile.tunnelEnabled) {
                Text(
                    "Direct — bypasses wstunnel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = switchEnabled,
            modifier = Modifier.testTag(tagTunnelSwitch(profile.id)),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListBar(
    onExportAll: () -> Unit,
    exportEnabled: Boolean,
    onOpenLog: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    TopAppBar(
        title = { Text("wg-tun") },
        actions = {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag(TAG_OVERFLOW)) {
                Icon(Icons.Default.MoreVert, contentDescription = "More")
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("Export all as ZIP") },
                    enabled = exportEnabled,
                    onClick = {
                        menuOpen = false
                        onExportAll()
                    },
                    modifier = Modifier.testTag(TAG_EXPORT_ALL),
                )
                DropdownMenuItem(
                    text = { Text("Log") },
                    onClick = {
                        menuOpen = false
                        onOpenLog()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Settings") },
                    onClick = {
                        menuOpen = false
                        onOpenSettings()
                    },
                )
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionBar(
    count: Int,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    TopAppBar(
        title = { Text("$count selected") },
        navigationIcon = {
            IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, contentDescription = "Leave selection")
            }
        },
        actions = {
            IconButton(onClick = onSelectAll, modifier = Modifier.testTag(TAG_SELECT_ALL)) {
                Icon(Icons.Default.SelectAll, contentDescription = "Select all")
            }
            IconButton(onClick = onExport, modifier = Modifier.testTag(TAG_EXPORT_SELECTED)) {
                Icon(Icons.Default.Upload, contentDescription = "Export selected")
            }
            IconButton(onClick = onDelete, modifier = Modifier.testTag(TAG_DELETE_SELECTED)) {
                Icon(Icons.Default.Delete, contentDescription = "Delete selected")
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
    )
}

/** The dimmed launcher icon and a hint, exactly as the official app does it. */
@Composable
private fun EmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.testTag(TAG_EMPTY_STATE),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // The launcher *foreground* layer, not @mipmap/ic_launcher: the latter is an adaptive
        // icon, which is a <adaptive-icon> XML that painterResource cannot load at all.
        Image(
            painter = painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.size(140.dp).alpha(0.33f),
        )
        Spacer(Modifier.height(24.dp))
        Text(
            "Add a tunnel with the button below",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
    }
}

/** Kept so a caller can show progress without importing Material3 directly. */
@Composable
internal fun LoadingScreen(modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}
