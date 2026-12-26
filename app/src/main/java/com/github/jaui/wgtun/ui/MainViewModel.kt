package com.github.jaui.wgtun.ui

import android.content.Context
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.github.jaui.wgtun.data.ConfigExporter
import com.github.jaui.wgtun.data.ConfigImporter
import com.github.jaui.wgtun.data.ImportResult
import com.github.jaui.wgtun.data.ImportedTunnel
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.data.WgConfigForm
import com.github.jaui.wgtun.tunnel.LogBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Everything the screens share: where we are, which profiles exist, what is being edited.
 *
 * Exists for two reasons beyond tidiness. Unsaved edits used to die on rotation, because the form
 * lived in a `remember` and `LaunchedEffect(Unit)` reloaded from the database on recreation. And
 * saves used to run in a `rememberCoroutineScope`, which is cancelled when the composition leaves
 * — a save could be abandoned halfway by navigating away from it.
 *
 * Deliberately *not* in here: starting and stopping the tunnel. That needs an Activity for the VPN
 * consent dialog, and routing it through here would mean handing the ViewModel a Context it has no
 * other use for. [activate] does the persistent half and hands back the profile; the screen does
 * the rest.
 */
internal class MainViewModel(
    private val repository: ProfileRepository,
    private val savedState: SavedStateHandle,
    /**
     * Overridable so a test can cancel it.
     *
     * `viewModelScope` runs on `Dispatchers.Main` and is only cancelled when the framework clears
     * the ViewModel, which a unit test cannot do — `clear()` is internal. A coroutine still
     * waiting on Room would then resume after the test finished, and resetting the Main
     * dispatcher underneath it throws in whichever test happened to run next. The same seam
     * `TunnelOrchestrator` and `ProfileRepository` already use.
     */
    injectedScope: CoroutineScope? = null,
    /** Where files are read and written, and QR codes are searched for in photographs. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val scope: CoroutineScope = injectedScope ?: viewModelScope

    // -- navigation ---------------------------------------------------------------------

    private val backStack: StateFlow<ArrayList<String>> =
        savedState.getStateFlow(KEY_BACK_STACK, arrayListOf(Screen.List.route))

    val screen: StateFlow<Screen> = backStack
        .map { Screen.of(it.last()) }
        .stateIn(scope, SharingStarted.Eagerly, Screen.List)

    fun navigateTo(destination: Screen) {
        // Never twice in a row: a double tap on a list row would otherwise need two backs.
        if (backStack.value.lastOrNull() == destination.route) return
        savedState[KEY_BACK_STACK] = ArrayList(backStack.value + destination.route)
        clearSelection()
        lockSecrets()
    }

    /** Replaces the top entry, for "save in the editor, land on the detail view". */
    fun replaceWith(destination: Screen) {
        val stack = ArrayList(backStack.value)
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
        // Usually that is where the editor was opened from, and one copy of it is enough.
        if (stack.last() != destination.route) stack += destination.route
        savedState[KEY_BACK_STACK] = stack
        lockSecrets()
    }

    /** @return false when there is nothing left to pop, so the system can handle the back press. */
    fun goBack(): Boolean {
        if (selection.value.isNotEmpty()) {
            clearSelection()
            return true
        }
        val stack = backStack.value
        if (stack.size <= 1) return false
        // However the editor is left, what was in it is not needed any more.
        if (Screen.of(stack.last()) is Screen.Editor) setEditorForm(null)
        savedState[KEY_BACK_STACK] = ArrayList(stack.dropLast(1))
        lockSecrets()
        return true
    }

    // -- profiles -----------------------------------------------------------------------

    // Eagerly rather than WhileSubscribed: this ViewModel lives exactly as long as the screen it
    // serves, so there is no idle period worth unsubscribing for -- and `.value` is read from
    // places that are not composables, where "empty because nobody is collecting" would be a bug
    // that only appears under some navigation orders.
    val profiles: StateFlow<List<Profile>> = repository.profiles
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    // There is deliberately no `profile(id)` helper here any more.
    //
    // It read `profiles.value`, and a composable calling it got a plain property access rather
    // than a Compose state read — so a screen that used it and nothing else from the list never
    // subscribed to the list, and never saw a change that arrived after it was composed. That is
    // exactly how the detail view came to show a stale profile after a save. Composition reads
    // the collected `profiles`; everything else reads `repository.byId`.

    // -- messages -----------------------------------------------------------------------

    /** Something that went wrong, or that the user has to know to be able to go on. */
    data class Message(val title: String, val text: String)

    private val _message = MutableStateFlow<Message?>(null)
    val message: StateFlow<Message?> = _message.asStateFlow()

    fun report(title: String, text: String) {
        LogBuffer.appendInternal("$title: $text")
        _message.value = Message(title, text)
    }

    fun dismissMessage() {
        _message.value = null
    }

    /**
     * Persists any pending edits to [id] and makes it the active profile.
     *
     * @return the profile as saved, so the caller can decide whether VPN consent is needed, or
     *         null with [lastValidationError] set when it is not startable.
     */
    suspend fun activate(id: Long): Profile? {
        try {
            val profile = repository.byId(id) ?: return null
            val problem = profile.startProblem()
            if (problem != null) {
                _lastValidationError.value = problem
                return null
            }
            _lastValidationError.value = null
            repository.setActive(id)
            return profile
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report("Tunnel not started", reason(e))
            return null
        }
    }

    /**
     * Runs [action] on [scope] and reports what goes wrong in it.
     *
     * For everything that touches the database or a file. A full disk is enough to make that
     * fail, and unhandled it does not just close the app: the tunnel runs in the same process,
     * so it ends as well and the traffic goes on without it.
     */
    fun launchReporting(failure: String, action: suspend () -> Unit): Job = scope.launch {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(failure, reason(e))
        }
    }

    private fun reason(e: Exception): String = "Reason: ${(e.message ?: "$e").take(MAX_REASON)}"

    private val _lastValidationError = MutableStateFlow<String?>(null)
    val lastValidationError: StateFlow<String?> = _lastValidationError.asStateFlow()

    fun dismissValidationError() {
        _lastValidationError.value = null
    }

    /**
     * @param stopTunnel takes the tunnel down if it runs on one of [ids], and says whether that
     *        worked. A profile is not deleted from under its own tunnel: that would go on running
     *        with a configuration nobody can see, and with nothing left to switch it off by.
     */
    fun delete(ids: Set<Long>, stopTunnel: suspend () -> Boolean = { true }) {
        launchReporting("Not everything was deleted") {
            if (!stopTunnel()) {
                report("Nothing deleted", "The tunnel could not be stopped. Try again.")
                return@launchReporting
            }
            ids.mapNotNull { repository.byId(it) }.forEach { repository.delete(it) }
            clearSelection()
        }
    }

    // -- starting a tunnel ----------------------------------------------------------------

    /**
     * Remembers which profile is waiting for Android's VPN consent dialog.
     *
     * In the saved state because the dialog is another activity: this one may be recreated, or
     * the whole process gone, by the time the answer arrives.
     */
    fun awaitVpnConsent(id: Long) {
        savedState[KEY_PENDING_START] = id
    }

    /** The profile the consent was for, once. */
    fun takePendingStart(): Long? = savedState.remove<Long>(KEY_PENDING_START)

    // -- secrets --------------------------------------------------------------------------

    /**
     * What the user has been asked to confirm.
     *
     * Kept here and not captured in a callback, because the activity that asked may not be the
     * one that gets the answer. Not in the saved state on purpose: a confirmation is not worth
     * anything to a process that did not ask for it.
     */
    private var pendingConfirmation: Guarded? = null

    private val _secretsUnlocked = MutableStateFlow(false)

    /** Whether the screen that is open may show keys as text. Ends when it is left. */
    val secretsUnlocked: StateFlow<Boolean> = _secretsUnlocked.asStateFlow()

    private val _qrProfileId = MutableStateFlow<Long?>(null)

    /** The profile whose QR code is on screen. */
    val qrProfileId: StateFlow<Long?> = _qrProfileId.asStateFlow()

    /** Has to be followed by [onConfirmed] or [onConfirmationFailed]. */
    fun requestConfirmation(action: Guarded) {
        pendingConfirmation = action
    }

    fun onConfirmed() {
        val action = pendingConfirmation ?: return
        pendingConfirmation = null
        when (action) {
            is Guarded.Export -> prepareExport(action.profileIds)
            is Guarded.ShowQrCode -> _qrProfileId.value = action.profileId
            Guarded.RevealSecrets -> _secretsUnlocked.value = true
        }
    }

    fun onConfirmationFailed(message: String?) {
        pendingConfirmation = null
        message?.let { report("Not confirmed", it) }
    }

    /** Hides whatever was unlocked: the screen was left, or the app went to the background. */
    fun lockSecrets() {
        _secretsUnlocked.value = false
        _qrProfileId.value = null
    }

    fun dismissQrCode() {
        _qrProfileId.value = null
    }

    // -- writing files --------------------------------------------------------------------

    /** Asks the screen to open the "save as" dialog. */
    data class ExportRequest(val fileName: String, val isArchive: Boolean)

    private val _exportRequest = MutableStateFlow<ExportRequest?>(null)
    val exportRequest: StateFlow<ExportRequest?> = _exportRequest.asStateFlow()

    private fun prepareExport(ids: List<Long>) {
        launchReporting("Export failed") {
            val profiles = ids.mapNotNull { repository.byId(it) }
            if (profiles.isEmpty()) return@launchReporting
            // The dialog is another app, during which this one may be recreated or killed.
            savedState[KEY_PENDING_EXPORT] = profiles.map { it.id }.toLongArray()
            _exportRequest.value = profiles.singleOrNull()
                ?.let { ExportRequest(ConfigExporter.fileName(it), isArchive = false) }
                ?: ExportRequest(ConfigExporter.ZIP_FILE_NAME, isArchive = true)
        }
    }

    fun onExportDialogOpened() {
        _exportRequest.value = null
    }

    fun cancelExport() {
        savedState.remove<LongArray>(KEY_PENDING_EXPORT)
    }

    /** Writes what the export dialog was opened for into the file the user picked. */
    fun writeExport(open: () -> OutputStream?) {
        val ids = savedState.remove<LongArray>(KEY_PENDING_EXPORT)
        write("Export", open) { out ->
            val profiles = ids.orEmpty().map { id ->
                repository.byId(id) ?: throw IOException("A tunnel is no longer there.")
            }
            when (profiles.size) {
                0 -> throw IOException("The app no longer knows what was to be exported.")
                1 -> out.write(ConfigExporter.toConfText(profiles.single()).toByteArray())
                else -> ConfigExporter.toZip(profiles, out)
            }
        }
    }

    fun writeLog(open: () -> OutputStream?) =
        write("Saving the log", open) { it.write(LogBuffer.asText().toByteArray()) }

    /**
     * The file already exists by now, since the dialog created it. So every way this can go wrong
     * leaves something behind that looks like a backup, and the user has to be told it is not.
     */
    private fun write(
        what: String,
        open: () -> OutputStream?,
        content: suspend (OutputStream) -> Unit,
    ) {
        scope.launch {
            try {
                withContext(io) {
                    val out = open() ?: throw IOException("The file could not be opened.")
                    out.use { content(it) }
                }
                LogBuffer.appendInternal("$what: done")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = (e.message ?: "$e").take(MAX_REASON)
                report("$what failed", "$message The file is not usable, try again.")
            }
        }
    }

    private fun LongArray?.orEmpty(): LongArray = this ?: LongArray(0)

    // -- the editor ---------------------------------------------------------------------

    /**
     * What the editor currently holds, or null when it is not open.
     *
     * In here rather than a `remember` in the composable, and that is the fix for a reported bug
     * rather than tidiness. It used to live in `WgTunApp` as
     * `editorForm ?: FormState.from(...).also { editorForm = it }` — a state write during
     * composition. Saving set it back to null *synchronously* while the database write was still
     * in flight, so the very next recomposition re-seeded the editor from the profile as it was
     * **before** the save. The typed value was still on screen from the caller's captured copy,
     * which is why it looked like the first save had done nothing and the second one worked.
     *
     * Nothing writes it during composition now, and it is only cleared once the save has landed.
     *
     * The saved state only gets [EditorState]'s excerpt of it, without the secrets.
     */
    val editorForm: StateFlow<FormState?> get() = _editorForm

    private val _editorForm = MutableStateFlow<FormState?>(null)

    /** What the editor was opened with, to tell edits from what is safely stored. */
    private var storedForm: FormState = FormState()

    private fun setEditorForm(form: FormState?) {
        _editorForm.value = form
        if (form == null) savedState.remove<Bundle>(KEY_EDITOR)
        else savedState[KEY_EDITOR] = EditorState.save(form, storedForm)
    }

    private fun restoreEditor(editor: Screen.Editor) {
        val saved = savedState.get<Bundle>(KEY_EDITOR)
        launchReporting("The editor could not be restored") {
            val stored = load(editor.profileId)
            if (stored == null || saved == null) {
                goBack()
                return@launchReporting
            }
            storedForm = stored
            val (form, lost) = EditorState.restore(saved, stored)
            setEditorForm(form)
            if (lost.isNotEmpty()) {
                report(
                    "Check your changes",
                    "Android closed the app while you were editing. Secrets are never kept " +
                        "outside the app, so these are not what you had entered: " +
                        lost.joinToString(", ") + ".",
                )
            }
        }
    }

    /** @return null if there is no such profile */
    private suspend fun load(id: Long): FormState? =
        if (id == Screen.NEW_PROFILE_ID) newForm() else repository.byId(id)?.let(FormState::from)

    /**
     * Loads [id] into the editor and navigates there — in that order, so the screen never
     * composes without a form and never has to invent one.
     *
     * Read through [ProfileRepository.byId] rather than the cached list: right after a save the
     * cache can still hold the previous version, and seeding the editor from it is how a stale
     * edit gets written back over a fresh one.
     */
    fun openEditor(id: Long) {
        launchReporting("The editor could not be opened") {
            storedForm = load(id) ?: return@launchReporting
            setEditorForm(storedForm)
            navigateTo(Screen.Editor(id))
        }
    }

    fun updateEditorForm(form: FormState) = setEditorForm(form)

    /**
     * Persists what the editor holds, then — and only then — lands on its detail view. If that
     * fails, the editor stays open with everything in it.
     *
     * Ignored while an earlier call is still at it: a second tap would store a new profile twice.
     *
     * @param runningProfileId the profile a tunnel is up with, if any. Saving does not touch that
     *        tunnel, so [restartOffer] is raised if this is the one that was edited.
     */
    fun saveEditor(runningProfileId: Long? = null) {
        val form = editorForm.value ?: return
        if (saving?.isActive == true) return
        saving = launchReporting("Not saved") {
            val before = repository.byId(form.id)
            val profile = form.toProfile()
            val id = repository.save(profile)
            setEditorForm(null)
            replaceWith(Screen.Detail(id))
            if (id == runningProfileId && profile != before) _restartOffer.value = id
        }
    }

    private var saving: Job? = null

    private val _restartOffer = MutableStateFlow<Long?>(null)

    /** A profile that was changed while its tunnel is up, which goes on with the old values. */
    val restartOffer: StateFlow<Long?> = _restartOffer.asStateFlow()

    fun dismissRestartOffer() {
        _restartOffer.value = null
    }

    fun cancelEditor() {
        setEditorForm(null)
        goBack()
    }

    /**
     * A blank form with a key pair already generated.
     *
     * Generated up front rather than by the user pressing "generate" first: a profile without a
     * private key cannot be saved, so that press is a step with no decision in it.
     *
     * `wgFormEdited = true` so the generated key is what gets written on save. It also means
     * saving is refused until a peer has a public key, which is correct — a tunnel with an
     * interface and nothing to talk to is not a tunnel.
     *
     * Certificate verification is on here and only here. [Profile] and [FormState] keep "off" as
     * their default, because that is what a stored or imported profile without the setting means.
     */
    private fun newForm(): FormState = FormState(name = "", tlsVerify = true).withWgForm(
        WgConfigForm(privateKey = WgConfigForm.generatePrivateKey())
    )

    // -- multi-select ("action mode") ----------------------------------------------------

    private val selectionState: StateFlow<LongArray> =
        savedState.getStateFlow(KEY_SELECTION, LongArray(0))

    val selection: StateFlow<Set<Long>> = selectionState
        .map { it.toSet() }
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    fun toggleSelection(id: Long) {
        val next = selection.value.let { if (id in it) it - id else it + id }
        savedState[KEY_SELECTION] = next.toLongArray()
    }

    fun selectAll() {
        savedState[KEY_SELECTION] = profiles.value.map { it.id }.toLongArray()
    }

    fun clearSelection() {
        if (selectionState.value.isNotEmpty()) savedState[KEY_SELECTION] = LongArray(0)
    }

    // -- import -------------------------------------------------------------------------

    private val _importResult = MutableStateFlow<ImportResult?>(null)

    /** Set when an import needs the user to choose, or to be told what was dropped. */
    val importResult: StateFlow<ImportResult?> = _importResult.asStateFlow()

    private val _importError = MutableStateFlow<String?>(null)
    val importError: StateFlow<String?> = _importError.asStateFlow()

    /**
     * Imports every usable tunnel in [stream], saving each as its own profile.
     *
     * Unlike the old single-screen app, an import no longer overwrites what is on screen: a ZIP
     * with four tunnels produces four profiles. The dialog is only raised when something was
     * dropped and the user deserves to know why.
     */
    fun import(stream: InputStream, displayName: String?) {
        importText { ConfigImporter.import(stream, displayName) }
    }

    /** The QR path: the scanned text is a `.conf` and goes through the same reader. */
    fun importText(text: String, displayName: String? = null) {
        importText { ConfigImporter.import(text.byteInputStream(), displayName) }
    }

    /**
     * The file path. [read] opens the document as well, so that one which cannot be opened is
     * reported like one that cannot be understood.
     */
    fun importDocument(read: () -> ImportResult) = importText(read)

    private fun importText(read: () -> ImportResult) {
        _importError.value = null
        scope.launch {
            val result = try {
                withContext(io) { read() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Errors as well: a file that is far too large must not take the tunnel with it.
                _importError.value = e.message?.take(MAX_REASON) ?: "Import failed."
                return@launch
            }

            if (!saveAll(result.usable)) return@launch
            // Silence only when everything was taken and nothing needs explaining.
            if (result.skipped.isNotEmpty() ||
                result.usable.size != result.tunnels.size ||
                result.usable.any { it.wstunnel?.remarks().orEmpty().isNotEmpty() }
            ) {
                _importResult.value = result
            }
            if (result.isEmpty) {
                _importError.value = "Nothing importable was found in that file."
            }
        }
    }

    /** @return false if not all of them could be stored, which has then been reported */
    private suspend fun saveAll(tunnels: List<ImportedTunnel>): Boolean {
        val ids = mutableListOf<Long>()
        try {
            tunnels.forEach { ids += repository.save(it.toProfile()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report("Import failed", "${ids.size} of ${tunnels.size} tunnels were saved. ${reason(e)}")
            return false
        }
        // A single import is almost always meant to be used right away.
        ids.singleOrNull()?.let { navigateTo(Screen.Detail(it)) }
        return true
    }

    fun dismissImportResult() {
        _importResult.value = null
    }

    fun dismissImportError() {
        _importError.value = null
    }

    // Last, because what is launched here may run at once and needs everything above to exist.
    init {
        // The editor is open but empty: the process was gone in the meantime.
        (Screen.of(backStack.value.last()) as? Screen.Editor)?.let(::restoreEditor)

        scope.launch {
            // The list is allowed to be empty -- an empty state is a better first impression than
            // a "Default" profile nobody asked for -- but the legacy migration must still run.
            try {
                repository.migrateLegacySettingsIfNeeded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(
                    "Earlier settings not taken over",
                    "They are still there, and this is tried again the next time the app starts. " +
                        reason(e),
                )
            }
        }
    }

    companion object {
        private const val KEY_BACK_STACK = "backStack"
        private const val KEY_SELECTION = "selection"
        private const val KEY_EDITOR = "editor"
        private const val KEY_PENDING_START = "pendingStart"
        private const val KEY_PENDING_EXPORT = "pendingExport"

        /** Enough for any sentence, and short of what a parser may quote from a file. */
        private const val MAX_REASON = 300

        /**
         * The name this ViewModel and its saved state go by.
         *
         * Fixed rather than derived from the class, whose name changes from one release build to
         * the next. And not the one earlier versions used: their state contains a serialised form
         * under a class name that no longer exists, and merely looking at it would crash.
         */
        const val KEY = "main-v2"

        fun factory(context: Context): ViewModelProvider.Factory {
            val application = context.applicationContext
            return viewModelFactory {
                initializer {
                    MainViewModel(ProfileRepository(application), createSavedStateHandle())
                }
            }
        }
    }
}

