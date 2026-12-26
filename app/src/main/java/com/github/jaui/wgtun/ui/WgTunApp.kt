package com.github.jaui.wgtun.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.jaui.wgtun.data.AppSettings
import com.github.jaui.wgtun.data.ConfigExporter
import com.github.jaui.wgtun.data.ConfigImporter
import com.github.jaui.wgtun.data.ImportResult
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.QrCode
import com.github.jaui.wgtun.service.TunnelService
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.tunnel.TunnelState
import com.github.jaui.wgtun.ui.screen.LoadingScreen
import com.github.jaui.wgtun.ui.screen.LogScreen
import com.github.jaui.wgtun.ui.screen.SettingsScreen
import com.github.jaui.wgtun.ui.screen.TunnelDetailScreen
import com.github.jaui.wgtun.ui.screen.TunnelEditorScreen
import com.github.jaui.wgtun.ui.screen.TunnelListScreen
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.OutputStream

/**
 * The whole app: navigation, the Android-facing plumbing, and the dialogs that outlive a screen.
 *
 * Everything that needs a `Context` — the document picker, the QR scanner, the VPN consent dialog,
 * starting the service — lives here rather than in [MainViewModel], which keeps that testable
 * without a device. The ViewModel owns what survives a rotation; this owns what needs the system.
 *
 * @param prepareVpn `VpnService.prepare`: null if this app may open a VPN interface, otherwise the
 *        dialog that asks for it. `GoBackend` does the same check and would just fail with
 *        `VPN_NOT_AUTHORIZED`, so it has to be settled before the service is started. The default
 *        grants it, so the app can be rendered in tests.
 * @param confirmOwner asks the user to prove that the device is theirs, with a reason to show, and
 *        answers through [MainViewModel.onConfirmed]. By default there is nothing to prove.
 */
@Composable
internal fun WgTunApp(
    viewModel: MainViewModel = viewModel(
        key = MainViewModel.KEY,
        factory = MainViewModel.factory(LocalContext.current),
    ),
    prepareVpn: () -> Intent? = { null },
    confirmOwner: (reason: String) -> Unit = { viewModel.onConfirmed() },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { AppSettings(context.applicationContext) }

    val screen by viewModel.screen.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    // Which one is running, not which one is marked active: see TunnelService.
    val runningProfileId by TunnelService.runningProfileId.collectAsStateWithLifecycle()
    val selection by viewModel.selection.collectAsStateWithLifecycle()
    val state by TunnelService.state.collectAsStateWithLifecycle()
    val lastError by TunnelService.lastError.collectAsStateWithLifecycle()
    val log by LogBuffer.snapshot.collectAsStateWithLifecycle()
    val statistics by TunnelService.statistics.collectAsStateWithLifecycle()
    val importResult by viewModel.importResult.collectAsStateWithLifecycle()
    val importError by viewModel.importError.collectAsStateWithLifecycle()
    val validationError by viewModel.lastValidationError.collectAsStateWithLifecycle()
    val editorForm by viewModel.editorForm.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val secretsUnlocked by viewModel.secretsUnlocked.collectAsStateWithLifecycle()
    val qrProfileId by viewModel.qrProfileId.collectAsStateWithLifecycle()
    val exportRequest by viewModel.exportRequest.collectAsStateWithLifecycle()
    val restartOffer by viewModel.restartOffer.collectAsStateWithLifecycle()
    val blockOnFailure by settings.blockOnFailure.collectAsStateWithLifecycle(false)

    var sheetOpen by remember { mutableStateOf(false) }

    val activity = LocalActivity.current
    BackHandler(enabled = true) { if (!viewModel.goBack()) activity?.finish() }

    // -- Android-facing launchers -------------------------------------------------------

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val app = context.applicationContext
        viewModel.importDocument { readDocument(app, uri) }
    }

    val qrScanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { viewModel.importText(it) }
    }

    val exportTo = { uri: Uri? ->
        if (uri == null) viewModel.cancelExport()
        else viewModel.writeExport { context.openForWriting(uri) }
    }
    val zipSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ConfigExporter.ZIP_MIME_TYPE),
        exportTo,
    )
    val confSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ConfigExporter.CONF_MIME_TYPE),
        exportTo,
    )

    val logSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) viewModel.writeLog { context.openForWriting(uri) }
    }

    LaunchedEffect(exportRequest) {
        val request = exportRequest ?: return@LaunchedEffect
        viewModel.onExportDialogOpened()
        (if (request.isArchive) zipSaver else confSaver).launch(request.fileName)
    }

    val vpnConsent = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val id = viewModel.takePendingStart()
        when {
            result.resultCode != Activity.RESULT_OK -> viewModel.report(
                "Tunnel not started",
                "VPN permission was not granted. If Android did not even ask, another VPN app is " +
                    "set to always-on in its VPN settings.",
            )
            id != null -> TunnelService.start(context, id, restart = true)
            else -> viewModel.report("Tunnel not started", "Switch it on again.")
        }
    }

    /** Validates, settles VPN consent, then starts — replacing whatever is running. */
    fun startTunnel(id: Long) {
        scope.launch {
            val ready = viewModel.activate(id) ?: return@launch
            val consent = if (ready.managesWireGuard) prepareVpn() else null
            if (consent == null) {
                TunnelService.start(context, id, restart = true)
            } else {
                viewModel.awaitVpnConsent(id)
                vpnConsent.launch(consent)
            }
        }
    }

    fun setTunnelState(profile: Profile, up: Boolean) =
        if (up) startTunnel(profile.id) else TunnelService.stop(context)

    fun confirm(action: Guarded) {
        viewModel.requestConfirmation(action)
        confirmOwner(action.reason)
    }

    fun export(toExport: List<Profile>) {
        if (toExport.isNotEmpty()) confirm(Guarded.Export(toExport.map { it.id }))
    }

    fun delete(ids: Set<Long>) {
        val app = context.applicationContext
        viewModel.delete(ids) {
            // Asked when it is about to happen, not when the dialog was confirmed.
            val state = TunnelService.state.value
            val isUp = state.isActive || state == TunnelState.STOPPING
            if (isUp && TunnelService.runningProfileId.value in ids) TunnelService.stopAndAwait(app)
            else true
        }
    }

    // -- screens ------------------------------------------------------------------------

    when (val current = screen) {
        is Screen.List -> TunnelListScreen(
            profiles = profiles,
            runningProfileId = runningProfileId,
            state = state,
            lastError = lastError,
            selection = selection,
            onOpen = { viewModel.navigateTo(Screen.Detail(it)) },
            onToggleSelection = viewModel::toggleSelection,
            onSelectAll = viewModel::selectAll,
            onClearSelection = viewModel::clearSelection,
            onDeleteSelected = { delete(selection) },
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
                // Only for the profile that is actually running -- showing another profile's
                // detail view with live counters on it would be a lie.
                val isRunning = profile.id == runningProfileId
                TunnelDetailScreen(
                    profile = profile,
                    isActive = isRunning && state.isActive,
                    isBusy = state.isBusy,
                    state = if (isRunning) state else TunnelState.IDLE,
                    lastError = lastError.takeIf { isRunning },
                    statistics = if (isRunning) statistics else emptyList(),
                    onBack = { viewModel.goBack() },
                    // Loaded from the database rather than from the profile this screen is
                    // rendering: right after a save the cached list can still hold the previous
                    // version, and editing from that writes a stale copy back.
                    onEdit = { viewModel.openEditor(profile.id) },
                    onSetTunnelState = { setTunnelState(profile, it) },
                    onShowQrCode = { confirm(Guarded.ShowQrCode(profile.id)) },
                    onExport = { export(listOf(profile)) },
                    onDelete = {
                        delete(setOf(profile.id))
                        viewModel.goBack()
                    },
                    secretsUnlocked = secretsUnlocked,
                    onUnlockSecrets = { confirm(Guarded.RevealSecrets) },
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
                    onSave = { viewModel.saveEditor(runningProfileId.takeIf { state.isActive }) },
                    // What is being typed in for the first time is no secret from whoever does.
                    secretsUnlocked = current.isNew || secretsUnlocked,
                    onUnlockSecrets = { confirm(Guarded.RevealSecrets) },
                )
            }
        }

        is Screen.Log -> LogScreen(
            lines = log.lines,
            firstNumber = log.firstNumber,
            onBack = { viewModel.goBack() },
            onShare = { logSaver.launch("wg-tun-log.txt") },
        )

        is Screen.Settings -> SettingsScreen(
            profileCount = profiles.size,
            onBack = { viewModel.goBack() },
            onExportAll = { export(profiles) },
            onOpenLog = { viewModel.navigateTo(Screen.Log) },
            blockOnFailure = blockOnFailure,
            onBlockOnFailureChange = {
                viewModel.launchReporting("Setting not changed") { settings.setBlockOnFailure(it) }
            },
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

    profiles.firstOrNull { it.id == qrProfileId }?.let { profile ->
        QrCodeDialog(
            title = profile.name,
            payload = ConfigExporter.toConfText(profile),
            onDismiss = viewModel::dismissQrCode,
        )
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

    message?.let { (title, text) ->
        AlertDialog(
            onDismissRequest = viewModel::dismissMessage,
            title = { Text(title) },
            text = { Text(text) },
            confirmButton = { TextButton(onClick = viewModel::dismissMessage) { Text("OK") } },
        )
    }

    restartOffer?.let { id ->
        AlertDialog(
            onDismissRequest = viewModel::dismissRestartOffer,
            title = { Text("Restart the tunnel?") },
            text = {
                Text(
                    "It is still running with the previous settings. Your changes take effect " +
                        "when it is restarted, which interrupts the connection for a moment."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.dismissRestartOffer()
                    startTunnel(id)
                }) { Text("Restart") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissRestartOffer) { Text("Later") }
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

/** Reads a picked document, whichever kind it turns out to be. Blocks, and throws if it cannot. */
private fun readDocument(context: Context, uri: Uri): ImportResult {
    val resolver = context.contentResolver
    val name = uri.displayName(context)
    // The picker hands back configs and photographs of configs from the same dialog, so the
    // content type decides which reader gets it -- a JPEG fed to the config parser fails with
    // a message that says nothing about what went wrong.
    if (QrCode.isImage(resolver, uri)) {
        val text = QrCode.decode(resolver, uri)
            ?: throw IOException("No readable QR code was found in that picture.")
        return ConfigImporter.import(text.byteInputStream(), name)
    }
    val stream = resolver.openInputStream(uri) ?: throw IOException("The file could not be opened.")
    return stream.use { ConfigImporter.import(it, name) }
}

/**
 * Opens [uri] for replacing its content.
 *
 * "wt" and not the default "w", which since Android 10 no longer cuts the file off: overwriting an
 * export with a shorter one would leave the end of the old one behind the new.
 */
private fun Context.openForWriting(uri: Uri): OutputStream? =
    contentResolver.openOutputStream(uri, "wt")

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

