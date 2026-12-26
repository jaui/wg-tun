package com.github.jaui.wgtun.ui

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
 * Shown after an import when there is something to explain.
 *
 * A report rather than a picker. In the single-screen app an import replaced the one profile on
 * screen, so a ZIP with four tunnels meant choosing one of them; now every usable tunnel simply
 * becomes its own row in the list, and there is nothing left to choose. What remains worth showing
 * is what was *not* taken — an entry that silently fails to appear is a worse experience than one
 * that says why it could not be used — and what a file from somebody else sets up that is easily
 * overlooked, see [com.github.jaui.wgtun.data.WsTunnelSettings.remarks].
 *
 * Which is also why this is not raised when everything went in cleanly: there would be nothing on
 * it but an OK button.
 */
@Composable
fun ImportDialog(result: ImportResult, onDismiss: () -> Unit) {
    val imported = result.usable.size

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (imported > 0) "Imported $imported tunnel(s)" else "Nothing imported") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (result.isEmpty) {
                    Text("No WireGuard configuration was found in that file.")
                }

                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(result.tunnels) { tunnel -> TunnelRow(tunnel) }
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
private fun TunnelRow(tunnel: ImportedTunnel) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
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
                "called '${tunnel.tunnelName}' in Android's VPN settings",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
            tunnel.endpointHost != null -> Text(
                "endpoint ${tunnel.endpointHost}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
        if (tunnel.isUsable) {
            tunnel.wstunnel?.remarks().orEmpty().forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}
