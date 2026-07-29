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
) : ViewModel() {

    // -- navigation ---------------------------------------------------------------------

    private val backStack: StateFlow<ArrayList<String>> =
        savedState.getStateFlow(KEY_BACK_STACK, arrayListOf(Screen.List.route))

    val screen: StateFlow<Screen> = backStack
        .map { Screen.of(it.last()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Screen.List)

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
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeProfileId: StateFlow<Long?> = repository.activeProfileId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** For composition, which is already subscribed to [profiles]. */
    fun profile(id: Long): Profile? = profiles.value.firstOrNull { it.id == id }

    init {
        viewModelScope.launch {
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
        viewModelScope.launch {
            ids.mapNotNull { repository.byId(it) }.forEach { repository.delete(it) }
            clearSelection()
        }
    }

    /** Saves [profile] and returns to its detail view. */
    fun save(profile: Profile) {
        viewModelScope.launch {
            val id = repository.save(profile)
            replaceWith(Screen.Detail(id))
        }
    }

    // -- multi-select ("action mode") ----------------------------------------------------

    private val selectionState: StateFlow<LongArray> =
        savedState.getStateFlow(KEY_SELECTION, LongArray(0))

    val selection: StateFlow<Set<Long>> = selectionState
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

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
        viewModelScope.launch {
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
