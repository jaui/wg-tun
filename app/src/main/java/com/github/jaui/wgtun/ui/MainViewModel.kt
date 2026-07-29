package com.github.jaui.wgtun.ui

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.github.jaui.wgtun.data.ConfigImporter
import com.github.jaui.wgtun.data.ImportResult
import com.github.jaui.wgtun.data.ImportedTunnel
import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.ProfileRepository
import com.github.jaui.wgtun.data.WgConfigForm
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.InputStream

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
    }

    /** Replaces the top entry, for "save in the editor, land on the detail view". */
    fun replaceWith(destination: Screen) {
        val stack = ArrayList(backStack.value)
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
        stack += destination.route
        savedState[KEY_BACK_STACK] = stack
    }

    /** @return false when there is nothing left to pop, so the system can handle the back press. */
    fun goBack(): Boolean {
        if (selection.value.isNotEmpty()) {
            clearSelection()
            return true
        }
        val stack = backStack.value
        if (stack.size <= 1) return false
        savedState[KEY_BACK_STACK] = ArrayList(stack.dropLast(1))
        return true
    }

    // -- profiles -----------------------------------------------------------------------

    // Eagerly rather than WhileSubscribed: this ViewModel lives exactly as long as the screen it
    // serves, so there is no idle period worth unsubscribing for -- and `.value` is read from
    // places that are not composables, where "empty because nobody is collecting" would be a bug
    // that only appears under some navigation orders.
    val profiles: StateFlow<List<Profile>> = repository.profiles
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val activeProfileId: StateFlow<Long?> = repository.activeProfileId
        .stateIn(scope, SharingStarted.Eagerly, null)

    // There is deliberately no `profile(id)` helper here any more.
    //
    // It read `profiles.value`, and a composable calling it got a plain property access rather
    // than a Compose state read — so a screen that used it and nothing else from the list never
    // subscribed to the list, and never saw a change that arrived after it was composed. That is
    // exactly how the detail view came to show a stale profile after a save. Composition reads
    // the collected `profiles`; everything else reads `repository.byId`.

    init {
        scope.launch {
            repository.migrateLegacySettingsIfNeeded()
            // The list is allowed to be empty -- an empty state is a better first impression than
            // a "Default" profile nobody asked for -- but the legacy migration must still run.
        }
    }

    /**
     * Persists any pending edits to [id] and makes it the active profile.
     *
     * @return the profile as saved, so the caller can decide whether VPN consent is needed, or
     *         null with [lastValidationError] set when it is not startable.
     */
    suspend fun activate(id: Long): Profile? {
        val profile = repository.byId(id) ?: return null
        val problem = profile.validationError()
        if (problem != null) {
            _lastValidationError.value = problem
            return null
        }
        _lastValidationError.value = null
        repository.setActive(id)
        return profile
    }

    private val _lastValidationError = MutableStateFlow<String?>(null)
    val lastValidationError: StateFlow<String?> = _lastValidationError.asStateFlow()

    fun dismissValidationError() {
        _lastValidationError.value = null
    }

    fun delete(ids: Set<Long>) {
        scope.launch {
            ids.mapNotNull { repository.byId(it) }.forEach { repository.delete(it) }
            clearSelection()
        }
    }

    // -- the editor ---------------------------------------------------------------------

    /**
     * What the editor currently holds, or null when it is not open.
     *
     * In the `SavedStateHandle` rather than a `remember` in the composable, and that is the fix
     * for a reported bug rather than tidiness. It used to live in `WgTunApp` as
     * `editorForm ?: FormState.from(...).also { editorForm = it }` — a state write during
     * composition. Saving set it back to null *synchronously* while the database write was still
     * in flight, so the very next recomposition re-seeded the editor from the profile as it was
     * **before** the save. The typed value was still on screen from the caller's captured copy,
     * which is why it looked like the first save had done nothing and the second one worked.
     *
     * Nothing writes it during composition now, and it is only cleared once the save has landed.
     */
    val editorForm: StateFlow<FormState?> = savedState.getStateFlow(KEY_EDITOR_FORM, null)

    /**
     * Loads [id] into the editor and navigates there — in that order, so the screen never
     * composes without a form and never has to invent one.
     *
     * Read through [ProfileRepository.byId] rather than the cached list: right after a save the
     * cache can still hold the previous version, and seeding the editor from it is how a stale
     * edit gets written back over a fresh one.
     */
    fun openEditor(id: Long) {
        scope.launch {
            savedState[KEY_EDITOR_FORM] = if (id == Screen.NEW_PROFILE_ID) {
                newForm()
            } else {
                FormState.from(repository.byId(id) ?: Profile())
            }
            navigateTo(Screen.Editor(id))
        }
    }

    fun updateEditorForm(form: FormState) {
        savedState[KEY_EDITOR_FORM] = form
    }

    /** Persists what the editor holds, then — and only then — lands on its detail view. */
    fun saveEditor() {
        val form = editorForm.value ?: return
        scope.launch {
            val id = repository.save(form.toProfile())
            savedState[KEY_EDITOR_FORM] = null
            replaceWith(Screen.Detail(id))
        }
    }

    fun cancelEditor() {
        savedState[KEY_EDITOR_FORM] = null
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
     */
    private fun newForm(): FormState = FormState(name = "").withWgForm(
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

    private fun importText(read: () -> ImportResult) {
        _importError.value = null
        scope.launch {
            runCatching(read)
                .onSuccess { result ->
                    if (result.usable.isNotEmpty()) saveAll(result.usable)
                    // Silence only when everything was taken and nothing needs explaining.
                    if (result.skipped.isNotEmpty() || result.usable.size != result.tunnels.size) {
                        _importResult.value = result
                    }
                    if (result.isEmpty) {
                        _importError.value = "Nothing importable was found in that file."
                    }
                }
                .onFailure { _importError.value = it.message ?: "Import failed." }
        }
    }

    private suspend fun saveAll(tunnels: List<ImportedTunnel>) {
        var lastId = 0L
        tunnels.forEach { lastId = repository.save(it.toProfile()) }
        // A single import is almost always meant to be used right away.
        if (tunnels.size == 1) navigateTo(Screen.Detail(lastId))
    }

    fun dismissImportResult() {
        _importResult.value = null
    }

    fun dismissImportError() {
        _importError.value = null
    }

    companion object {
        private const val KEY_BACK_STACK = "backStack"
        private const val KEY_SELECTION = "selection"
        private const val KEY_EDITOR_FORM = "editorForm"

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

