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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.jaui.wgtun.data.ConfigImporter
import com.github.jaui.wgtun.data.ImportResult
import com.github.jaui.wgtun.data.ImportedTunnel
import com.github.jaui.wgtun.data.SettingsRepository
import com.github.jaui.wgtun.service.TunnelService
import com.github.jaui.wgtun.tunnel.WgTunnel
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.github.jaui.wgtun.tunnel.WstunnelConfig
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(ensureVpnPermission: ((Boolean) -> Unit) -> Unit = { it(true) }) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { SettingsRepository(context) }

    val state by TunnelService.state.collectAsStateWithLifecycle()
    val lastError by TunnelService.lastError.collectAsStateWithLifecycle()
    val logLines by LogBuffer.snapshot.collectAsStateWithLifecycle()

    var form by remember { mutableStateOf<FormState?>(null) }
    var importResult by remember { mutableStateOf<ImportResult?>(null) }
    var importError by remember { mutableStateOf<String?>(null) }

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

    // Load persisted settings once; afterwards the form is the source of truth so that typing
    // is not fought by the flow emitting on every save.
    LaunchedEffect(Unit) {
        form = FormState.from(repository.current())
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("wg-tun") }) },
    ) { padding ->
        val current = form
        if (current == null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) { CircularProgressIndicator() }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusCard(state = state, error = lastError)

            SettingsCard(
                form = current,
                enabled = !state.isActive,
                onChange = { form = it },
            )

            WireGuardCard(
                form = current,
                enabled = !state.isActive,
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
                            val config = current.toConfig()
                            repository.save(config)
                            // The consent dialog needs an Activity, so it has to be settled
                            // here -- the service can only fail with VPN_NOT_AUTHORIZED.
                            if (config.managesWireGuard) {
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

private fun Uri.displayName(context: Context): String? =
    context.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        ?: lastPathSegment?.substringAfterLast('/')

@Composable
internal fun StatusCard(state: TunnelState, error: String?) {
    val (label, tint) = when (state) {
        TunnelState.IDLE -> "Idle" to MaterialTheme.colorScheme.outline
        TunnelState.STARTING -> "Starting" to MaterialTheme.colorScheme.tertiary
        TunnelState.WS_UP -> "Transport up" to MaterialTheme.colorScheme.primary
        TunnelState.WG_UP -> "Connected" to MaterialTheme.colorScheme.primary
        TunnelState.STOPPING -> "Stopping" to MaterialTheme.colorScheme.tertiary
        TunnelState.FAILED -> "Failed" to MaterialTheme.colorScheme.error
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AssistChip(
                    onClick = {},
                    label = { Text(label) },
                    colors = AssistChipDefaults.assistChipColors(labelColor = tint),
                )
                if (state.isBusy) {
                    Spacer(Modifier.width(12.dp))
                    CircularProgressIndicator(Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                }
            }
            Text(
                text = when (state) {
                    TunnelState.WS_UP ->
                        "Transport only - no WireGuard config set. Point the official " +
                            "WireGuard app's Endpoint at 127.0.0.1 and set MTU 1280."
                    TunnelState.WG_UP ->
                        "WireGuard is running inside this app, through wstunnel."
                    else ->
                        "Paste a WireGuard config below to run the whole connection from this " +
                            "app, or leave it empty to act as transport for the official app."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (error != null) {
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
internal fun SettingsCard(form: FormState, enabled: Boolean, onChange: (FormState) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Server", style = MaterialTheme.typography.titleMedium)

            OutlinedTextField(
                value = form.serverUrl,
                onValueChange = { onChange(form.copy(serverUrl = it.trim())) },
                label = { Text("Server URL") },
                placeholder = { Text("wss://example.org:443") },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().testTag(TAG_SERVER_URL),
            )
            OutlinedTextField(
                value = form.pathPrefix,
                onValueChange = { onChange(form.copy(pathPrefix = it.trim())) },
                label = { Text("HTTP upgrade path prefix (optional)") },
                supportingText = {
                    Text("Only needed if the server was started with one. Stays on this device.")
                },
                singleLine = true,
                enabled = enabled,
                visualTransformation = PasswordVisualTransformation(),
                // Password keyboard type as well as the masking: it keeps the secret out of
                // the keyboard's suggestion and autocorrect dictionaries.
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().testTag(TAG_PATH_PREFIX),
            )

            HorizontalDivider()
            Text("Forwarding", style = MaterialTheme.typography.titleMedium)

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NumberField(
                    value = form.localPort,
                    onValueChange = { onChange(form.copy(localPort = it)) },
                    label = "Local UDP port",
                    enabled = enabled,
                    modifier = Modifier.weight(1f).testTag(TAG_LOCAL_PORT),
                )
                NumberField(
                    value = form.remotePort,
                    onValueChange = { onChange(form.copy(remotePort = it)) },
                    label = "Remote port",
                    enabled = enabled,
                    modifier = Modifier.weight(1f).testTag(TAG_REMOTE_PORT),
                )
            }
            OutlinedTextField(
                value = form.remoteHost,
                onValueChange = { onChange(form.copy(remoteHost = it.trim())) },
                label = { Text("Remote host (as seen by the server)") },
                supportingText = {
                    Text("Usually 127.0.0.1 -- the server runs with --restrict-to localhost:51820.")
                },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().testTag(TAG_REMOTE_HOST),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NumberField(
                    value = form.udpTimeoutSec,
                    onValueChange = { onChange(form.copy(udpTimeoutSec = it)) },
                    label = "UDP timeout (s)",
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = form.rustLog,
                    onValueChange = { onChange(form.copy(rustLog = it.trim())) },
                    label = { Text("RUST_LOG") },
                    singleLine = true,
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
internal fun WireGuardCard(
    form: FormState,
    enabled: Boolean,
    onChange: (FormState) -> Unit,
    onImport: () -> Unit = {},
    importError: String? = null,
) {
    // Validate as the user types: a config that only fails at Start, after the transport is
    // already up, is a much worse place to find out.
    val problem = remember(form.wgConfig) {
        if (form.wgConfig.isBlank()) null
        else runCatching {
            WgConfigTransformer.tunnelled(
                form.wgConfig,
                form.localPort.toIntOrNull() ?: 51820,
                "x.y.z",
                form.mtu.toIntOrNull() ?: WgConfigTransformer.TUNNELLED_MTU,
            )
        }.exceptionOrNull()?.message
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "WireGuard",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                NumberField(
                    value = form.mtu,
                    onValueChange = { onChange(form.copy(mtu = it)) },
                    label = "MTU",
                    enabled = enabled,
                    modifier = Modifier.width(120.dp).testTag(TAG_MTU),
                )
            }
            Text(
                "Import the WireGuard app's ZIP export, or paste a .conf. Endpoint, MTU, " +
                    "keepalive and the excluded package are rewritten automatically — import " +
                    "the original unchanged.",
                style = MaterialTheme.typography.bodySmall,
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onImport,
                    enabled = enabled,
                    modifier = Modifier.testTag(TAG_IMPORT),
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Import .zip / .conf")
                }
                if (form.wgConfig.isNotBlank()) {
                    Text(
                        form.tunnelName,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.testTag(TAG_TUNNEL_NAME),
                    )
                }
            }

            if (importError != null) {
                Text(
                    importError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            OutlinedTextField(
                value = form.wgConfig,
                onValueChange = { onChange(form.copy(wgConfig = it)) },
                label = { Text("WireGuard config (optional)") },
                placeholder = { Text("[Interface]\nPrivateKey = ...\nAddress = ...") },
                enabled = enabled,
                isError = problem != null,
                supportingText = {
                    when {
                        problem != null -> Text(problem)
                        form.wgConfig.isBlank() -> Text("Empty: act as transport only.")
                        else -> Text("Looks valid.")
                    }
                },
                textStyle = LocalTextStyle.current.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                ),
                minLines = 4,
                maxLines = 12,
                modifier = Modifier.fillMaxWidth().testTag(TAG_WG_CONFIG),
            )
        }
    }
}

@Composable
private fun NumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { input -> onValueChange(input.filter { it.isDigit() }) },
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}

@Composable
private fun BatteryOptimisationHint(context: Context) {
    val powerManager = remember { context.getSystemService(PowerManager::class.java) }
    var exempt by remember {
        mutableStateOf(powerManager.isIgnoringBatteryOptimizations(context.packageName))
    }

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
                exempt = powerManager.isIgnoringBatteryOptimizations(context.packageName)
            }) { Text("Exempt app") }
        }
    }
}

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
                    Text(
                        text = line,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = if (line.contains(" * ")) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            Color.Unspecified
                        },
                    )
                }
            }
        }
    }
}

// Test tags, so UI tests can address fields unambiguously -- several of them legitimately
// hold the same text (both ports default to 51820).
internal const val TAG_SERVER_URL = "field:serverUrl"
internal const val TAG_PATH_PREFIX = "field:pathPrefix"
internal const val TAG_LOCAL_PORT = "field:localPort"
internal const val TAG_REMOTE_PORT = "field:remotePort"
internal const val TAG_REMOTE_HOST = "field:remoteHost"
internal const val TAG_WG_CONFIG = "field:wgConfig"
internal const val TAG_MTU = "field:mtu"
internal const val TAG_IMPORT = "action:import"
internal const val TAG_TUNNEL_NAME = "label:tunnelName"

/** String-backed mirror of [WstunnelConfig] so half-typed numbers do not blow up. */
internal data class FormState(
    val serverUrl: String,
    val pathPrefix: String,
    val localPort: String,
    val remoteHost: String,
    val remotePort: String,
    val udpTimeoutSec: String,
    val rustLog: String,
    val wgConfig: String = "",
    val mtu: String = WgConfigTransformer.TUNNELLED_MTU.toString(),
    val tunnelName: String = WgTunnel.DEFAULT_NAME,
) {
    fun toConfig() = WstunnelConfig(
        serverUrl = serverUrl,
        pathPrefix = pathPrefix,
        localPort = localPort.toIntOrNull() ?: 0,
        remoteHost = remoteHost,
        remotePort = remotePort.toIntOrNull() ?: 0,
        udpTimeoutSec = udpTimeoutSec.toIntOrNull() ?: 0,
        rustLog = rustLog,
        wgConfig = wgConfig,
        mtu = mtu.toIntOrNull() ?: WgConfigTransformer.TUNNELLED_MTU,
        tunnelName = tunnelName,
    )

    /**
     * Takes over an imported tunnel.
     *
     * Only the host of the original `Endpoint` is used, and only to pre-fill an empty server
     * field. `remoteHost` and `remotePort` are deliberately left alone: the wstunnel server runs
     * with `--restrict-to localhost:51820`, so from its point of view the forwarding target is
     * its own loopback — deriving it from the public address in the config would produce a
     * setting that looks plausible and never works.
     *
     * The port is guessed as 443 rather than taken from the endpoint, because the endpoint port
     * is WireGuard's UDP port, not the wstunnel one. An existing entry is never overwritten.
     */
    fun applyImported(tunnel: ImportedTunnel): FormState = copy(
        wgConfig = tunnel.originalText,
        tunnelName = tunnel.name,
        serverUrl = when {
            serverUrl.isNotBlank() -> serverUrl
            tunnel.endpointHost != null -> "wss://${tunnel.endpointHost}:443"
            else -> serverUrl
        },
    )

    companion object {
        fun from(config: WstunnelConfig) = FormState(
            serverUrl = config.serverUrl,
            pathPrefix = config.pathPrefix,
            localPort = config.localPort.toString(),
            remoteHost = config.remoteHost,
            remotePort = config.remotePort.toString(),
            udpTimeoutSec = config.udpTimeoutSec.toString(),
            rustLog = config.rustLog,
            wgConfig = config.wgConfig,
            mtu = config.mtu.toString(),
            tunnelName = config.tunnelName,
        )
    }
}
