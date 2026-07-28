package com.github.jaui.wgtun.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.jaui.wgtun.data.ConfigImporter
import com.github.jaui.wgtun.data.ImportResult
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.service.TunnelService
import com.github.jaui.wgtun.tunnel.LogBuffer
import kotlinx.coroutines.launch

/**
 * The app's single screen: pick a profile, edit it, start it, watch the log.
 *
 * Holds the form state for everything below it. The profile is loaded from the database **once**
 * and the form is the source of truth from then on — observing the database instead would mean
 * every save emits a new value and fights whatever the user is currently typing.
 *
 * Edits are persisted on Start, and on switching or adding a profile, so leaving a half-finished
 * profile does not discard it.
 *
 * @param ensureVpnPermission asks for VPN consent and reports whether it was granted. Injected
 *        because the consent dialog can only be raised from an Activity; `GoBackend` would
 *        otherwise just fail with `VPN_NOT_AUTHORIZED`. The default grants unconditionally so
 *        the screen can be rendered in tests.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(ensureVpnPermission: ((Boolean) -> Unit) -> Unit = { it(true) }) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { ProfileRepository(context) }

    val state by TunnelService.state.collectAsStateWithLifecycle()
    val lastError by TunnelService.lastError.collectAsStateWithLifecycle()
    val logLines by LogBuffer.snapshot.collectAsStateWithLifecycle()
    val profiles by repository.profiles.collectAsStateWithLifecycle(initialValue = emptyList())

    var form by remember { mutableStateOf<FormState?>(null) }
    var importResult by remember { mutableStateOf<ImportResult?>(null) }
    var importError by remember { mutableStateOf<String?>(null) }

    // Load once. Afterwards the form is the source of truth, so typing is not fought by the
    // database emitting on every save.
    LaunchedEffect(Unit) {
        repository.migrateLegacySettingsIfNeeded()
        form = FormState.from(repository.currentActive() ?: repository.ensureAtLeastOne())
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importError = null
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ConfigImporter.import(stream, uri.displayName(context))
            } ?: error("The selected file could not be opened.")
        }.onSuccess { result ->
            val single = result.usable.singleOrNull()
            // Skip the dialog only when there is exactly one usable tunnel and nothing to
            // explain -- otherwise the user should see what was dropped and why.
            if (single != null && result.tunnels.size == 1 && result.skipped.isEmpty()) {
                form = form?.applyImported(single)
            } else {
                importResult = result
            }
        }.onFailure { importError = it.message ?: "Import failed." }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("wg-tun") }) }) { padding ->
        val current = form
        if (current == null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) { CircularProgressIndicator() }
            return@Scaffold
        }

        val editable = !state.isActive

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusCard(state = state, error = lastError, profileName = current.name)

            ProfileBar(
                form = current,
                profiles = profiles,
                enabled = editable,
                onChange = { form = it },
                onSelect = { profile ->
                    scope.launch {
                        // Keep edits to the profile being left, then switch.
                        repository.save(current.toProfile())
                        repository.setActive(profile.id)
                        form = FormState.from(profile)
                    }
                },
                onAdd = {
                    scope.launch {
                        repository.save(current.toProfile())
                        val id = repository.save(Profile(name = "New profile"))
                        repository.setActive(id)
                        form = FormState.from(Profile(id = id, name = "New profile"))
                    }
                },
                onDelete = {
                    scope.launch {
                        repository.delete(current.toProfile())
                        form = FormState.from(repository.currentActive() ?: repository.ensureAtLeastOne())
                    }
                },
            )

            ServerCard(form = current, enabled = editable, onChange = { form = it })

            WireGuardCard(
                form = current,
                enabled = editable,
                onChange = { form = it },
                onImport = { picker.launch(IMPORT_MIME_TYPES) },
                importError = importError,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = {
                        scope.launch {
                            val profile = current.toProfile()
                            val id = repository.save(profile)
                            repository.setActive(id)
                            form = current.copy(id = id)
                            // The consent dialog needs an Activity, so it has to be settled
                            // here -- the service can only fail with VPN_NOT_AUTHORIZED.
                            if (profile.managesWireGuard) {
                                ensureVpnPermission { granted ->
                                    if (granted) TunnelService.start(context)
                                }
                            } else {
                                TunnelService.start(context)
                            }
                        }
                    },
                    enabled = !state.isActive && !state.isBusy,
                ) { Text("Start") }

                OutlinedButton(
                    onClick = { TunnelService.stop(context) },
                    enabled = state.isActive,
                ) { Text("Stop") }
            }

            BatteryOptimisationHint(context)

            LogCard(lines = logLines)
        }

        importResult?.let { result ->
            ImportDialog(
                result = result,
                onPick = { tunnel ->
                    form = form?.applyImported(tunnel)
                    importResult = null
                },
                onDismiss = { importResult = null },
            )
        }
    }
}

/**
 * WireGuard exports are ZIPs, but people also hand around single `.conf` files, and file
 * providers are inconsistent about the MIME type they report for either. The importer sniffs the
 * actual content, so the filter here is only about what the picker offers.
 */
private val IMPORT_MIME_TYPES = arrayOf(
    "application/zip",
    "application/x-zip-compressed",
    "application/octet-stream",
    "text/plain",
    "*/*",
)

/**
 * The picked document's file name, used as the tunnel name for a bare `.conf`.
 *
 * Falls back to the last path segment: a `file://` Uri has no DocumentsProvider behind it, so
 * the query returns null rather than a name.
 */
private fun Uri.displayName(context: Context): String? =
    context.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        ?: lastPathSegment?.substringAfterLast('/')

/**
 * Offers the battery-optimisation exemption, and disappears once it is granted.
 *
 * Not cosmetic: without the exemption Android will eventually kill the foreground service, and
 * the tunnel dies with no obvious cause from the user's side.
 */
@Composable
private fun BatteryOptimisationHint(context: Context) {
    val powerManager = remember { context.getSystemService(PowerManager::class.java) }
    var exempt by remember {
        mutableStateOf(powerManager.isIgnoringBatteryOptimizations(context.packageName))
    }

    // Re-check on return from system settings, otherwise the hint lingers until some unrelated
    // recomposition happens to refresh it.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        exempt = powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    if (exempt) return

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Battery optimisation is active", style = MaterialTheme.typography.titleSmall)
            Text(
                "Android may kill the tunnel in the background. Exempt the app to keep it up.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = {
                @Suppress("BatteryLife")
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    "package:${context.packageName}".toUri(),
                )
                runCatching { context.startActivity(intent) }
            }) { Text("Exempt app") }
        }
    }
}

/**
 * wstunnel's output, plus the app's own notes about what it is doing.
 *
 * Lines the app wrote itself are marked and tinted, so "the transport reported its listener" is
 * distinguishable from wstunnel saying so. The copy button exists because this is what gets
 * pasted into a bug report — and why the path prefix is redacted before it ever lands here.
 */
@Composable
internal fun LogCard(lines: List<String>) {
    val context = LocalContext.current
    val listState = rememberLazyListState()

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.animateScrollToItem(lines.lastIndex)
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Log", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                IconButton(onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText("wg-tun log", LogBuffer.asText()))
                }) { Icon(Icons.Default.ContentCopy, contentDescription = "Copy log") }
                IconButton(onClick = { LogBuffer.clear() }) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Clear log")
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(280.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                    .padding(8.dp),
            ) {
                if (lines.isEmpty()) {
                    item {
                        Text(
                            "No output yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                }
                items(lines) { line ->
                    // The marker sits at a fixed column because LogBuffer writes the "HH:mm:ss "
                    // prefix itself -- unlike a search for " * ", this cannot be tripped by a
                    // wstunnel line that happens to contain the same three characters.
                    val internal = line.getOrNull(LogBuffer.MARKER_COLUMN) == '*'
                    val base = if (internal) MaterialTheme.colorScheme.primary else LocalContentColor.current
                    Text(
                        text = ansiAnnotated(line, base),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
            }
        }
    }
}
