package com.github.jaui.wgtun.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/**
 * The three ways to get a tunnel in, as offered by the official app's `add_tunnels_bottom_sheet`.
 *
 * "From file" covers what used to be the only route, ZIP or bare `.conf`, and now also a photo of
 * a QR code — the picker hands both back from the same dialog and the caller sorts them out.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddTunnelSheet(
    onDismiss: () -> Unit,
    onFromFile: () -> Unit,
    onFromQrCode: () -> Unit,
    onCreateEmpty: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "Add a tunnel",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            SheetItem(
                icon = Icons.Default.FolderOpen,
                label = "Import from file",
                description = "A .zip export, a single .conf, or a picture of a QR code",
                tag = TAG_SHEET_FROM_FILE,
                onClick = onFromFile,
            )
            SheetItem(
                icon = Icons.Default.QrCodeScanner,
                label = "Scan QR code",
                description = "Point the camera at another device's screen",
                tag = TAG_SHEET_FROM_QR,
                onClick = onFromQrCode,
            )
            SheetItem(
                icon = Icons.Default.Edit,
                label = "Create from scratch",
                description = "An empty profile with a freshly generated key pair",
                tag = TAG_SHEET_EMPTY,
                onClick = onCreateEmpty,
            )
        }
    }
}

@Composable
private fun SheetItem(
    icon: ImageVector,
    label: String,
    description: String,
    tag: String,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
            Spacer(Modifier.width(20.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
    Spacer(Modifier.height(4.dp))
}
