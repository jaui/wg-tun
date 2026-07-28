package com.github.jaui.wgtun.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.jaui.wgtun.data.ImportResult
import com.github.jaui.wgtun.data.ImportedTunnel

/**
 * Shown after an import when there is something to choose or something to explain.
 *
 * Unusable entries stay visible with their reason rather than being filtered out — a tunnel that
 * silently fails to appear is a worse experience than one that says why it cannot be used.
 */
@Composable
fun ImportDialog(
    result: ImportResult,
    onPick: (ImportedTunnel) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (result.usable.size > 1) "Choose a tunnel" else "Import") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (result.isEmpty) {
                    Text("No WireGuard configuration was found in that file.")
                }

                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(result.tunnels) { tunnel ->
                        TunnelRow(tunnel = tunnel, onPick = onPick)
                    }
                }

                if (result.skipped.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Ignored", style = MaterialTheme.typography.labelMedium)
                    result.skipped.forEach {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun TunnelRow(tunnel: ImportedTunnel, onPick: (ImportedTunnel) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (tunnel.isUsable) Modifier.clickable { onPick(tunnel) } else Modifier)
            .padding(vertical = 6.dp),
    ) {
        Text(
            text = tunnel.name,
            style = MaterialTheme.typography.bodyLarge,
            color = if (tunnel.isUsable) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.outline
            },
        )
        when {
            tunnel.problem != null -> Text(
                tunnel.problem,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            tunnel.wasRenamed -> Text(
                "renamed from '${tunnel.sourceName}' to fit WireGuard's naming rules",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
            tunnel.endpointHost != null -> Text(
                "endpoint ${tunnel.endpointHost}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}
