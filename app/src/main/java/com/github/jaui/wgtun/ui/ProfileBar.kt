package com.github.jaui.wgtun.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import com.github.jaui.wgtun.data.Profile

/**
 * Names the current profile and switches between saved ones.
 *
 * Only one profile can run at a time — `GoBackend` takes a running tunnel down before starting
 * another — so this is a selector, not a set of independent toggles.
 */
@Composable
internal fun ProfileBar(
    form: FormState,
    profiles: List<Profile>,
    enabled: Boolean,
    onChange: (FormState) -> Unit,
    onSelect: (Profile) -> Unit,
    onAdd: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = form.name,
                    onValueChange = { onChange(form.copy(name = it)) },
                    label = { Text("Profile") },
                    singleLine = true,
                    enabled = enabled,
                    isError = form.name.isBlank(),
                    modifier = Modifier.weight(1f).testTag(TAG_PROFILE_NAME),
                )

                IconButton(
                    onClick = { menuOpen = true },
                    enabled = enabled && profiles.size > 1,
                    modifier = Modifier.testTag(TAG_PROFILE_MENU),
                ) {
                    Icon(Icons.Default.SwapHoriz, contentDescription = "Switch profile")
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    profiles.forEach { profile ->
                        DropdownMenuItem(
                            text = { Text(profile.name) },
                            onClick = {
                                menuOpen = false
                                onSelect(profile)
                            },
                        )
                    }
                }

                IconButton(onClick = onAdd, enabled = enabled) {
                    Icon(Icons.Default.Add, contentDescription = "New profile")
                }
                IconButton(
                    onClick = { confirmDelete = true },
                    // Never leave the app with nothing to show.
                    enabled = enabled && profiles.size > 1,
                ) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete profile")
                }
            }

            Text(
                if (profiles.size > 1) {
                    "${profiles.size} profiles - only one can run at a time."
                } else {
                    "Changes are saved when you press Start."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete '${form.name}'?") },
            text = { Text("The WireGuard config stored in this profile is deleted with it.") },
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
