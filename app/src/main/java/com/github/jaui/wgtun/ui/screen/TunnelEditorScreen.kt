package com.github.jaui.wgtun.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.github.jaui.wgtun.data.WgPeerForm
import com.github.jaui.wgtun.ui.AddPeerButton
import com.github.jaui.wgtun.ui.FormState
import com.github.jaui.wgtun.ui.InterfaceEditorCard
import com.github.jaui.wgtun.ui.PeerEditorCard
import com.github.jaui.wgtun.ui.RawConfigCard
import com.github.jaui.wgtun.ui.TAG_SAVE
import com.github.jaui.wgtun.ui.WsTunnelEditorCard
import kotlinx.coroutines.launch

/**
 * Editing one profile, laid out like the official app's `tunnel_editor_fragment`: interface card,
 * peer cards, "add peer" — with the wstunnel card and a raw-text escape hatch added.
 *
 * Save validates first. [FormState.validationError] covers both halves, and refusing here beats
 * finding out at start time, with the transport already up.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TunnelEditorScreen(
    form: FormState,
    isNew: Boolean,
    onChange: (FormState) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    secretsUnlocked: Boolean,
    onUnlockSecrets: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isNew) "New tunnel" else "Edit tunnel") },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Default.Close, contentDescription = "Discard")
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            val problem = form.validationError()
                            if (problem == null) {
                                onSave()
                            } else {
                                scope.launch { snackbar.showSnackbar(problem) }
                            }
                        },
                        modifier = Modifier.testTag(TAG_SAVE),
                    ) {
                        Icon(Icons.Default.Check, contentDescription = "Save")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            InterfaceEditorCard(
                form = form,
                onChange = onChange,
                unlocked = secretsUnlocked,
                onUnlock = onUnlockSecrets,
            )

            WsTunnelEditorCard(form = form, enabled = true, onChange = onChange)

            val wg = form.wgForm
            if (wg != null) {
                wg.peers.forEachIndexed { index, peer ->
                    PeerEditorCard(
                        peer = peer,
                        onChange = { updated ->
                            val peers = wg.peers.toMutableList().also { it[index] = updated }
                            onChange(form.withWgForm(wg.copy(peers = peers)))
                        },
                        // The last remaining peer cannot be removed: a config without one is not
                        // a config, and "add peer" would be the only way back.
                        onRemove = if (wg.peers.size > 1) {
                            {
                                val peers = wg.peers.toMutableList().also { it.removeAt(index) }
                                onChange(form.withWgForm(wg.copy(peers = peers)))
                            }
                        } else {
                            null
                        },
                    )
                }
                AddPeerButton(
                    onClick = { onChange(form.withWgForm(wg.copy(peers = wg.peers + WgPeerForm()))) },
                )
                // Only worth saying while it is actually a constraint. A direct profile takes as
                // many peers as WireGuard does, and telling it otherwise would be wrong.
                if (form.isTunnelled) {
                    Text(
                        "Only one peer can be routed through wstunnel — its endpoint is what " +
                            "gets pointed at the local listener. Turn the transport off to use " +
                            "more.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }

            RawConfigCard(
                form = form,
                onChange = onChange,
                unlocked = secretsUnlocked,
                onUnlock = onUnlockSecrets,
            )
        }
    }
}
