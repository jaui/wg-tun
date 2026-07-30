package com.github.jaui.wgtun.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.jaui.wgtun.data.ConfigExporter
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.QrCode
import com.github.jaui.wgtun.service.TunnelService
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.ui.screen.LoadingScreen
import com.github.jaui.wgtun.ui.screen.LogScreen
import com.github.jaui.wgtun.ui.screen.SettingsScreen
import com.github.jaui.wgtun.ui.screen.TunnelDetailScreen
import com.github.jaui.wgtun.ui.screen.TunnelEditorScreen
import com.github.jaui.wgtun.ui.screen.TunnelListScreen
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch

/**
 * The whole app: navigation, the Android-facing plumbing, and the dialogs that outlive a screen.
 *
 * Everything that needs a `Context` — the document picker, the QR scanner, the VPN consent dialog,
 * starting the service — lives here rather than in [MainViewModel], which keeps that testable
 * without a device. The ViewModel owns what survives a rotation; this owns what needs the system.
 *
 * @param ensureVpnPermission asks for VPN consent and reports whether it was granted. Injected
 *        because the consent dialog can only be raised from an Activity; `GoBackend` would
 *        otherwise just fail with `VPN_NOT_AUTHORIZED`. The default grants unconditionally so the
 *        app can be rendered in tests.
 */
@Composable
internal fun WgTunApp(ensureVpnPermission: ((Boolean) -> Unit) -> Unit = { it(true) }) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val viewModel: MainViewModel = viewModel(factory = MainViewModel.factory(context))

    val screen by viewModel.screen.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()
    val selection by viewModel.selection.collectAsStateWithLifecycle()
    val state by TunnelService.state.collectAsStateWithLifecycle()
    val lastError by TunnelService.lastError.collectAsStateWithLifecycle()
    val logLines by LogBuffer.snapshot.collectAsStateWithLifecycle()
    val statistics by TunnelService.statistics.collectAsStateWithLifecycle()
    val importResult by viewModel.importResult.collectAsStateWithLifecycle()
    val importError by viewModel.importError.collectAsStateWithLifecycle()
    val validationError by viewModel.lastValidationError.collectAsStateWithLifecycle()
    val editorForm by viewModel.editorForm.collectAsStateWithLifecycle()

    var sheetOpen by remember { mutableStateOf(false) }
    var qrPayload by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pendingExport by remember { mutableStateOf<List<Profile>>(emptyList()) }

    val activity = LocalActivity.current
    BackHandler(enabled = true) { if (!viewModel.goBack()) activity?.finish() }

    // -- Android-facing launchers -------------------------------------------------------

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val resolver = context.contentResolver
        // The picker hands back configs and photographs of configs from the same dialog, so the
        // content type decides which reader gets it -- a JPEG fed to the config parser fails with
        // a message that says nothing about what went wrong.
        if (QrCode.isImage(resolver, uri)) {
            val text = runCatching { QrCode.decode(resolver, uri) }.getOrNull()
            if (text == null) {
                viewModel.importText("")
            } else {
                viewModel.importText(text, uri.displayName(context))
            }
        } else {
            runCatching { resolver.openInputStream(uri) }
                .getOrNull()
                ?.use { viewModel.import(it, uri.displayName(context)) }
        }
    }

    val qrScanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { viewModel.importText(it) }
    }

    val zipSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ConfigExporter.ZIP_MIME_TYPE)
    ) { uri ->
        val toExport = pendingExport
        pendingExport = emptyList()
        if (uri == null || toExport.isEmpty()) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use { ConfigExporter.toZip(toExport, it) }
        }.onFailure { LogBuffer.appendInternal("Export failed: ${it.message}") }
            .onSuccess { LogBuffer.appendInternal("Exported ${toExport.size} profile(s)") }
    }

    val confSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val profile = pendingExport.singleOrNull()
        pendingExport = emptyList()
        if (uri == null || profile == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(ConfigExporter.toConfText(profile).toByteArray())
            }
        }.onFailure { LogBuffer.appendInternal("Export failed: ${it.message}") }
    }

    val logSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(LogBuffer.asText().toByteArray())
            }
        }
    }

    /** Persists, settles VPN consent, then starts or stops the service. */
    fun setTunnelState(profile: Profile, up: Boolean) {
        if (!up) {
            TunnelService.stop(context)
            return
        }
        scope.launch {
            val ready = viewModel.activate(profile.id) ?: return@launch
            if (ready.managesWireGuard) {
                ensureVpnPermission { granted -> if (granted) TunnelService.start(context) }
            } else {
                TunnelService.start(context)
            }
        }
    }

    fun export(toExport: List<Profile>) {
        if (toExport.isEmpty()) return
        BiometricGate.require(context, "Exporting includes private keys") {
            pendingExport = toExport
            if (toExport.size == 1) {
                confSaver.launch(ConfigExporter.fileName(toExport.single()))
            } else {
                zipSaver.launch(ConfigExporter.ZIP_FILE_NAME)
            }
        }
    }

    // -- screens ------------------------------------------------------------------------

    when (val current = screen) {
        is Screen.List -> TunnelListScreen(
            profiles = profiles,
            activeProfileId = activeProfileId,
            state = state,
            lastError = lastError,
            selection = selection,
            onOpen = { viewModel.navigateTo(Screen.Detail(it)) },
            onToggleSelection = viewModel::toggleSelection,
            onSelectAll = viewModel::selectAll,
            onClearSelection = viewModel::clearSelection,
            onDeleteSelected = { viewModel.delete(selection) },
            onExport = ::export,
            onSetTunnelState = ::setTunnelState,
            onAdd = { sheetOpen = true },
            onOpenLog = { viewModel.navigateTo(Screen.Log) },
            onOpenSettings = { viewModel.navigateTo(Screen.Settings) },
        )

        is Screen.Detail -> {
            // From the collected list, not `viewModel.profile(id)`. That read `profiles.value`,
            // which is a plain property access rather than a Compose state read — so this branch
            // never subscribed to the profile list, and an edit that landed in the database
            // after the navigation had no way to reach the screen. That is the "only updates on
            // the second save" bug, and it lived here rather than in the editor.
            val profile = profiles.firstOrNull { it.id == current.profileId }
            if (profile == null) {
                // The row was deleted while its detail view was open.
                LoadingScreen(Modifier.fillMaxSize())
            } else {
                TunnelDetailScreen(
                    profile = profile,
                    isActive = profile.id == activeProfileId && state.isActive,
                    state = state,
                    // Only for the profile that is actually running -- showing another profile's
                    // detail view with live counters on it would be a lie.
                    statistics = if (profile.id == activeProfileId) statistics else emptyList(),
                    onBack = { viewModel.goBack() },
                    // Loaded from the database rather than from the profile this screen is
                    // rendering: right after a save the cached list can still hold the previous
                    // version, and editing from that writes a stale copy back.
                    onEdit = { viewModel.openEditor(profile.id) },
                    onSetTunnelState = { setTunnelState(profile, it) },
                    onShowQrCode = {
                        BiometricGate.require(context, "The code contains the private key") {
                            qrPayload = profile.name to ConfigExporter.toConfText(profile)
                        }
                    },
                    onExport = { export(listOf(profile)) },
                    onDelete = {
                        viewModel.delete(setOf(profile.id))
                        viewModel.goBack()
                    },
                )
            }
        }

        is Screen.Editor -> {
            // The form is loaded before navigation, so it is always here by the time this
            // composes. Nothing is written to it during composition -- that was the bug where a
            // rename only took on the second save.
            val form = editorForm
            if (form == null) {
                LoadingScreen(Modifier.fillMaxSize())
            } else {
                TunnelEditorScreen(
                    form = form,
                    isNew = current.isNew,
                    onChange = viewModel::updateEditorForm,
                    onCancel = viewModel::cancelEditor,
                    onSave = viewModel::saveEditor,
                )
            }
        }

        is Screen.Log -> LogScreen(
            lines = logLines,
            onBack = { viewModel.goBack() },
            onShare = { logSaver.launch("wg-tun-log.txt") },
        )

        is Screen.Settings -> SettingsScreen(
            profileCount = profiles.size,
            onBack = { viewModel.goBack() },
            onExportAll = { export(profiles) },
            onOpenLog = { viewModel.navigateTo(Screen.Log) },
        )
    }

    // -- overlays ----------------------------------------------------------------------

    if (sheetOpen) {
        AddTunnelSheet(
            onDismiss = { sheetOpen = false },
            onFromFile = {
                sheetOpen = false
                filePicker.launch(IMPORT_MIME_TYPES)
            },
            onFromQrCode = {
                sheetOpen = false
                qrScanner.launch(
                    ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setPrompt("Point the camera at the other device's QR code")
                        .setBeepEnabled(false)
                        // Locked, which is the library's default and was wrong to switch off:
                        // unlocked let its manifest's sensorLandscape take over, so the camera
                        // swung to landscape whatever the phone was doing. Locked, it fixes the
                        // orientation it launched in and stays there.
                        .setOrientationLocked(true)
                )
            },
            onCreateEmpty = {
                sheetOpen = false
                viewModel.openEditor(Screen.NEW_PROFILE_ID)
            },
        )
    }

    qrPayload?.let { (title, payload) ->
        QrCodeDialog(title = title, payload = payload, onDismiss = { qrPayload = null })
    }

    importResult?.let { result ->
        ImportDialog(result = result, onDismiss = viewModel::dismissImportResult)
    }

    importError?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::dismissImportError,
            title = { Text("Import failed") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissImportError) { Text("OK") }
            },
        )
    }

    validationError?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::dismissValidationError,
            title = { Text("Cannot start this tunnel") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissValidationError) { Text("OK") }
            },
        )
    }
}

/**
 * WireGuard exports are ZIPs, but people also hand around single `.conf` files and photographs of
 * QR codes, and file providers are inconsistent about the MIME type they report for any of them.
 * The importer sniffs the actual content, so the filter here is only about what the picker offers.
 */
private val IMPORT_MIME_TYPES = arrayOf(
    "application/zip",
    "application/x-zip-compressed",
    "application/octet-stream",
    "text/plain",
    "image/*",
    "*/*",
)

/**
 * The picked document's file name, used as the tunnel name for a bare `.conf`.
 *
 * Falls back to the last path segment: a `file://` Uri has no DocumentsProvider behind it, so the
 * query returns null rather than a name.
 */
private fun Uri.displayName(context: Context): String? =
    context.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        ?: lastPathSegment?.substringAfterLast('/')

