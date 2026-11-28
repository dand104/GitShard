package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.NoteService
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

enum class EditorSaveState {
    IDLE,
    DIRTY,
    SAVING,
    SAVED,
    ERROR,
}

data class EditorUiState(
    val vaultId: String,
    val notePath: VaultPath,
    val isLoading: Boolean = true,
    val loadError: String? = null,
    val saveState: EditorSaveState = EditorSaveState.IDLE,
    val fontSizeSp: Int = AppSettings.DEFAULT_FONT_SIZE_SP,
    val monospace: Boolean = false,
) {
    val displayTitle: String
        get() = notePath.nameWithoutExtension

    val folderSubtitle: String
        get() = notePath.folderPath
}

@OptIn(FlowPreview::class)
class EditorViewModel internal constructor(
    val vaultId: String,
    val notePath: VaultPath,
    private val readNote: suspend (vaultId: String, path: VaultPath) -> String,
    private val saveNote: suspend (vaultId: String, path: VaultPath, content: String) -> Unit,
    private val appPreferences: AppPreferences,
    private val appScope: CoroutineScope,
) : ViewModel() {

    constructor(
        vaultId: String,
        notePath: VaultPath,
        noteService: NoteService,
        appPreferences: AppPreferences,
        appScope: CoroutineScope,
    ) : this(
        vaultId = vaultId,
        notePath = notePath,
        readNote = noteService::readNote,
        saveNote = { id, path, content -> noteService.saveNote(id, path, content) },
        appPreferences = appPreferences,
        appScope = appScope,
    )

    val textFieldState = TextFieldState()

    private val _uiState = MutableStateFlow(EditorUiState(vaultId = vaultId, notePath = notePath))
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private val saveMutex = Mutex()
    @Volatile
    private var isLoaded = false
    @Volatile
    private var lastSavedContent = ""

    init {
        observePreferences()
        loadNote()
    }

    fun flushSave() {
        if (!isLoaded) return
        if (textFieldState.text.toString() == lastSavedContent) return
        appScope.launch {
            persistCurrent()
        }
    }

    fun retrySave() {
        if (!isLoaded) return
        viewModelScope.launch {
            persistCurrent()
        }
    }

    private fun observePreferences() {
        viewModelScope.launch {
            appPreferences.settings.collect { settings ->
                _uiState.update {
                    it.copy(
                        fontSizeSp = settings.editorFontSizeSp,
                        monospace = settings.editorMonospace,
                    )
                }
            }
        }
    }

    private fun loadNote() {
        viewModelScope.launch {
            try {
                val content = readNote(vaultId, notePath)
                lastSavedContent = content
                textFieldState.setTextAndPlaceCursorAtEnd(content)
                textFieldState.undoState.clearHistory()
                isLoaded = true
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadError = null,
                        saveState = EditorSaveState.SAVED,
                    )
                }
                startAutosaveObserver()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadError = e.message ?: "Unable to open note",
                    )
                }
            }
        }
    }

    private fun startAutosaveObserver() {
        viewModelScope.launch {
            snapshotFlow { textFieldState.text.toString() }
                .distinctUntilChanged()
                .drop(1)
                .onEach { current ->
                    val nextState = if (current == lastSavedContent) {
                        EditorSaveState.SAVED
                    } else {
                        EditorSaveState.DIRTY
                    }
                    if (_uiState.value.saveState != EditorSaveState.SAVING) {
                        _uiState.update { it.copy(saveState = nextState) }
                    }
                }
                .debounce(AUTOSAVE_DEBOUNCE_MILLIS.milliseconds)
                .collect {
                    persistCurrent()
                }
        }
    }

    private suspend fun persistCurrent() {
        withContext(NonCancellable) {
            saveMutex.withLock {
                if (!isLoaded) return@withLock
                val candidate = textFieldState.text.toString()
                if (candidate == lastSavedContent) {
                    if (_uiState.value.saveState != EditorSaveState.SAVED) {
                        _uiState.update { it.copy(saveState = EditorSaveState.SAVED) }
                    }
                    return@withLock
                }
                _uiState.update { it.copy(saveState = EditorSaveState.SAVING) }
                try {
                    saveNote(vaultId, notePath, candidate)
                    lastSavedContent = candidate
                    val stillDirty = textFieldState.text.toString() != candidate
                    _uiState.update {
                        it.copy(
                            saveState = if (stillDirty) EditorSaveState.DIRTY else EditorSaveState.SAVED,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _uiState.update { it.copy(saveState = EditorSaveState.ERROR) }
                }
            }
        }
    }

    override fun onCleared() {
        flushSave()
    }

    private companion object {
        const val AUTOSAVE_DEBOUNCE_MILLIS = 700L
    }
}
