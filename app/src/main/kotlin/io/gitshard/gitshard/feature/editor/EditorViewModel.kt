package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.NoteService
import io.gitshard.gitshard.data.SaveNoteResult
import io.gitshard.gitshard.data.db.dao.BacklinkItem
import io.gitshard.gitshard.data.db.dao.GraphDao
import io.gitshard.gitshard.data.db.dao.NoteDao
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.AppSettings
import io.gitshard.gitshard.data.sync.VaultExternalChange
import io.gitshard.gitshard.data.sync.VaultSyncCoordinator
import io.gitshard.gitshard.data.sync.VaultSyncState
import io.gitshard.gitshard.git.ConflictParser
import io.gitshard.gitshard.git.SyncResult
import io.gitshard.gitshard.markdown.LinkResolution
import io.gitshard.gitshard.markdown.TaskLineMutator
import io.gitshard.gitshard.markdown.TaskMutationResult
import io.gitshard.gitshard.markdown.VaultPathIndex
import io.gitshard.gitshard.markdown.WikilinkResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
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

sealed interface ExternalFileChange {
    data class ModifiedOnDisk(
        val diskContent: String,
        val hasGitConflictMarkers: Boolean,
    ) : ExternalFileChange

    data object DeletedOnDisk : ExternalFileChange
}

sealed interface EditorEvent {
    data object ReloadedFromSync : EditorEvent
    data class ShowMessage(val message: String) : EditorEvent
    data class OpenNote(val vaultId: String, val notePath: String) : EditorEvent
    data class ScrollToHeading(val headingText: String) : EditorEvent
    data object Close : EditorEvent
}

data class EditorUiState(
    val vaultId: String,
    val notePath: VaultPath,
    val isNewNote: Boolean = false,
    val isLoading: Boolean = true,
    val loadError: String? = null,
    val saveState: EditorSaveState = EditorSaveState.IDLE,
    val isSyncing: Boolean = false,
    val externalChange: ExternalFileChange? = null,
    val fontSizeSp: Int = AppSettings.DEFAULT_FONT_SIZE_SP,
    val monospace: Boolean = false,
) {
    val displayTitle: String
        get() = notePath.nameWithoutExtension

    val folderSubtitle: String
        get() = notePath.folderPath
}

internal interface EditorNoteGateway {
    suspend fun readNote(vaultId: String, path: VaultPath): String
    suspend fun readNoteOrNull(vaultId: String, path: VaultPath): String?
    suspend fun saveNoteGuarded(
        vaultId: String,
        path: VaultPath,
        content: String,
        expectedBaseContent: String?,
    ): SaveNoteResult
    suspend fun saveConflictCopy(vaultId: String, originalPath: VaultPath, content: String): VaultPath
    suspend fun renameNoteByTitle(vaultId: String, from: VaultPath, newTitle: String): VaultPath
    suspend fun deleteNote(vaultId: String, path: VaultPath): Boolean
    suspend fun createNote(vaultId: String, title: String, folder: VaultPath?): VaultPath
    fun suggestNotes(vaultId: String, query: String, limit: Int): Flow<List<NoteEntity>>
    fun observeBacklinks(vaultId: String, targetPath: String): Flow<List<BacklinkItem>>
    suspend fun getAllNotePaths(vaultId: String): List<String>
}

private class DefaultEditorGateway(
    private val noteService: NoteService,
    private val noteDao: NoteDao,
    private val graphDao: GraphDao,
) : EditorNoteGateway {
    override suspend fun readNote(vaultId: String, path: VaultPath): String =
        noteService.readNote(vaultId, path)

    override suspend fun readNoteOrNull(vaultId: String, path: VaultPath): String? =
        noteService.readNoteOrNull(vaultId, path)

    override suspend fun saveNoteGuarded(
        vaultId: String,
        path: VaultPath,
        content: String,
        expectedBaseContent: String?,
    ): SaveNoteResult = noteService.saveNoteGuarded(vaultId, path, content, expectedBaseContent)

    override suspend fun saveConflictCopy(vaultId: String, originalPath: VaultPath, content: String): VaultPath =
        noteService.saveConflictCopy(vaultId, originalPath, content)

    override suspend fun renameNoteByTitle(vaultId: String, from: VaultPath, newTitle: String): VaultPath =
        noteService.renameNoteByTitle(vaultId, from, newTitle)

    override suspend fun deleteNote(vaultId: String, path: VaultPath): Boolean =
        noteService.deleteNote(vaultId, path)

    override suspend fun createNote(vaultId: String, title: String, folder: VaultPath?): VaultPath =
        noteService.createNote(vaultId = vaultId, title = title, folder = folder)

    override fun suggestNotes(vaultId: String, query: String, limit: Int): Flow<List<NoteEntity>> =
        noteDao.suggestNotes(vaultId, query, limit)

    override fun observeBacklinks(vaultId: String, targetPath: String): Flow<List<BacklinkItem>> =
        graphDao.observeBacklinks(vaultId, targetPath)

    override suspend fun getAllNotePaths(vaultId: String): List<String> =
        noteDao.getAllPaths(vaultId)
}

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class EditorViewModel internal constructor(
    val vaultId: String,
    val notePath: VaultPath,
    private val gateway: EditorNoteGateway,
    private val externalChanges: Flow<VaultExternalChange> = emptyFlow(),
    private val syncStateFlow: Flow<VaultSyncState> = emptyFlow(),
    private val syncVaultAction: suspend () -> SyncResult = { SyncResult.UpToDate },
    private val appPreferences: AppPreferences,
    private val appScope: CoroutineScope,
    private val dispatchers: AppDispatchers = AppDispatchers(),
    private val isNewNote: Boolean = false,
) : ViewModel() {

    constructor(
        vaultId: String,
        notePath: VaultPath,
        isNewNote: Boolean = false,
        noteService: NoteService,
        noteDao: NoteDao,
        graphDao: GraphDao,
        syncCoordinator: VaultSyncCoordinator,
        appPreferences: AppPreferences,
        appScope: CoroutineScope,
        dispatchers: AppDispatchers = AppDispatchers(),
    ) : this(
        vaultId = vaultId,
        notePath = notePath,
        gateway = DefaultEditorGateway(noteService, noteDao, graphDao),
        externalChanges = syncCoordinator.externalChanges,
        syncStateFlow = syncCoordinator.observeState(vaultId),
        syncVaultAction = { syncCoordinator.sync(vaultId) },
        appPreferences = appPreferences,
        appScope = appScope,
        dispatchers = dispatchers,
        isNewNote = isNewNote,
    )

    val titleFieldState = TextFieldState(
        initialText = if (isNewNote) "" else notePath.nameWithoutExtension,
    )
    val textFieldState = TextFieldState()

    private val currentPathFlow = MutableStateFlow(notePath)

    private val _uiState = MutableStateFlow(
        EditorUiState(vaultId = vaultId, notePath = notePath, isNewNote = isNewNote),
    )
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<EditorEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<EditorEvent> = _events.asSharedFlow()

    val wikilinkSuggestions: StateFlow<List<NoteEntity>> = snapshotFlow {
        MarkdownEditActions.detectWikilinkContext(
            text = textFieldState.text.toString(),
            selection = textFieldState.selection,
        )?.query
    }
        .distinctUntilChanged()
        .debounce { query -> if (query.isNullOrEmpty()) 0L else WIKILINK_SUGGESTION_DEBOUNCE_MILLIS }
        .flatMapLatest { query ->
            if (query == null) {
                flowOf(emptyList())
            } else {
                combine(
                    gateway.suggestNotes(vaultId, query, WIKILINK_SUGGESTION_LIMIT),
                    currentPathFlow,
                ) { notes, activePath ->
                    notes.filterNot { it.path == activePath.value }
                }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    val backlinks: StateFlow<List<BacklinkItem>> = currentPathFlow
        .flatMapLatest { path -> gateway.observeBacklinks(vaultId, path.value) }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    private val saveMutex = Mutex()
    private val loadedSignal = CompletableDeferred<Boolean>()

    @Volatile
    private var currentPath: VaultPath = notePath

    @Volatile
    private var hasRenamed = false

    @Volatile
    private var isLoaded = false

    @Volatile
    private var isDiscarded = false

    @Volatile
    private var isCleared = false

    @Volatile
    private var clearedSnapshot: String? = null

    @Volatile
    private var clearedTitleSnapshot: String? = null

    @Volatile
    private var lastSavedContent = ""

    @Volatile
    private var isSyncRequestActive = false

    @Volatile
    private var isCoordinatorSyncing = false

    init {
        observePreferences()
        observeExternalChanges()
        observeSyncState()
        loadNote()
    }

    fun insertWikilinkSuggestion(note: NoteEntity) {
        val currentSuggestions = wikilinkSuggestions.value
        val hasDuplicateTitle = currentSuggestions.count {
            it.title.equals(note.title, ignoreCase = true)
        } > 1
        val target = if (hasDuplicateTitle) {
            if (note.path.endsWith(".md", ignoreCase = true)) {
                note.path.dropLast(3)
            } else {
                note.path
            }
        } else {
            note.title
        }
        MarkdownEditActions.insertWikilinkSuggestion(textFieldState, target)
    }

    fun toggleTaskInPreview(lineNumber: Int) {
        if (!isLoaded || isDiscarded || _uiState.value.externalChange != null) return
        val current = textFieldState.text.toString()
        val result = TaskLineMutator.toggleTask(current, lineNumber)
        if (result !is TaskMutationResult.Updated) return
        val updated = result.content
        if (updated == current) return
        val diffIndex = current.indices.firstOrNull { current[it] != updated[it] } ?: return
        textFieldState.edit {
            if (diffIndex < length && updated.length == length) {
                replace(diffIndex, diffIndex + 1, updated[diffIndex].toString())
            } else {
                replace(0, length, updated)
            }
        }
    }

    fun openWikilink(rawTarget: String) {
        val trimmed = rawTarget.trim()
        if (trimmed.isEmpty()) return
        val hashIndex = trimmed.indexOf('#')
        val targetNote = if (hashIndex >= 0) trimmed.substring(0, hashIndex).trim() else trimmed
        val subpath = if (hashIndex >= 0) trimmed.substring(hashIndex).trim().takeIf { it.length > 1 } else null

        viewModelScope.launch {
            try {
                if (isLoaded && !isDiscarded && _uiState.value.externalChange == null) {
                    val snapshot = withContext(dispatchers.main) { textFieldState.text.toString() }
                    if (snapshot != lastSavedContent) {
                        persistSnapshot(candidate = snapshot, forceOverwrite = false)
                    }
                }
                val allPaths = withContext(dispatchers.io) {
                    gateway.getAllNotePaths(vaultId).mapNotNull(VaultPath::ofOrNull)
                }
                val index = withContext(dispatchers.default) { VaultPathIndex(allPaths) }
                when (val resolution = WikilinkResolver.resolve(currentPath, targetNote, subpath, index)) {
                    is LinkResolution.SelfHeading -> {
                        _events.tryEmit(EditorEvent.ScrollToHeading(resolution.subpath.removePrefix("#")))
                    }

                    is LinkResolution.Resolved -> {
                        when {
                            resolution.path == currentPath -> {
                                resolution.subpath?.let {
                                    _events.tryEmit(EditorEvent.ScrollToHeading(it.removePrefix("#")))
                                }
                            }
                            resolution.path.isMarkdown -> {
                                _events.tryEmit(EditorEvent.OpenNote(vaultId, resolution.path.value))
                            }
                            else -> {
                                _events.tryEmit(
                                    EditorEvent.ShowMessage("Preview for ${resolution.path.name} is not supported yet"),
                                )
                            }
                        }
                    }

                    is LinkResolution.Unresolved -> {
                        if (resolution.suggestedPath.isMarkdown) {
                            val created = gateway.createNote(
                                vaultId = vaultId,
                                title = resolution.suggestedPath.nameWithoutExtension,
                                folder = resolution.suggestedPath.parent,
                            )
                            _events.tryEmit(EditorEvent.OpenNote(vaultId, created.value))
                        } else {
                            _events.tryEmit(
                                EditorEvent.ShowMessage("Preview for ${resolution.suggestedPath.name} is not supported yet"),
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.tryEmit(EditorEvent.ShowMessage(e.message ?: "Unable to open link"))
            }
        }
    }

    fun commitTitleRename() {
        if (!isLoaded || isDiscarded || isCleared || _uiState.value.externalChange != null) return
        val desiredTitle = titleFieldState.text.toString()
        viewModelScope.launch {
            saveMutex.withLock {
                applyTitleRenameLocked(desiredTitle)
            }
        }
    }

    fun flushSave() {
        if (!isLoaded || isDiscarded || isCleared) return
        if (_uiState.value.externalChange != null) return
        val snapshot = textFieldState.text.toString()
        val titleSnapshot = titleFieldState.text.toString()
        val needsBodySave = snapshot != lastSavedContent
        val needsRename = shouldRenameFor(titleSnapshot)
        if (!needsBodySave && !needsRename) return
        appScope.launch {
            if (needsBodySave) {
                persistSnapshot(candidate = snapshot, forceOverwrite = false)
            }
            if (needsRename && _uiState.value.externalChange == null) {
                saveMutex.withLock { applyTitleRenameLocked(titleSnapshot) }
            }
        }
    }

    fun retrySave() {
        if (!isLoaded || isDiscarded || _uiState.value.externalChange != null) return
        val snapshot = textFieldState.text.toString()
        viewModelScope.launch {
            persistSnapshot(candidate = snapshot, forceOverwrite = false)
        }
    }

    fun syncNow() {
        if (!isLoaded || isDiscarded || isSyncRequestActive || isCoordinatorSyncing) return
        if (_uiState.value.externalChange != null) {
            _events.tryEmit(EditorEvent.ShowMessage("Resolve external change before syncing"))
            return
        }
        isSyncRequestActive = true
        val snapshot = textFieldState.text.toString()
        val titleSnapshot = titleFieldState.text.toString()
        viewModelScope.launch {
            try {
                if (snapshot != lastSavedContent || _uiState.value.saveState == EditorSaveState.ERROR) {
                    persistSnapshot(candidate = snapshot, forceOverwrite = false)
                }
                val current = _uiState.value
                if (current.externalChange == null && current.saveState != EditorSaveState.ERROR && shouldRenameFor(titleSnapshot)) {
                    saveMutex.withLock { applyTitleRenameLocked(titleSnapshot) }
                }
                if (current.externalChange != null || current.saveState == EditorSaveState.ERROR) {
                    return@launch
                }
                _uiState.update { it.copy(isSyncing = true) }
                val result = appScope.async { syncVaultAction() }.await()
                when (result) {
                    SyncResult.UpToDate -> _events.tryEmit(EditorEvent.ShowMessage("Already up to date"))
                    is SyncResult.Synced -> {
                        val label = if (result.pushed) "Synced" else "Committed locally"
                        _events.tryEmit(EditorEvent.ShowMessage(label))
                    }
                    is SyncResult.Conflicts -> {
                        _events.tryEmit(EditorEvent.ShowMessage("Sync conflicts in ${result.paths.size} file(s)"))
                    }
                    is SyncResult.Error -> _events.tryEmit(EditorEvent.ShowMessage(result.message))
                }
            } finally {
                isSyncRequestActive = false
                _uiState.update { it.copy(isSyncing = isCoordinatorSyncing) }
            }
        }
    }

    fun resolveUseDiskVersion() {
        if (!isLoaded) return
        viewModelScope.launch {
            saveMutex.withLock {
                val diskContent = try {
                    gateway.readNoteOrNull(vaultId, currentPath)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _uiState.update { it.copy(saveState = EditorSaveState.ERROR) }
                    return@withLock
                }
                if (diskContent == null) {
                    _uiState.update { it.copy(externalChange = ExternalFileChange.DeletedOnDisk) }
                    return@withLock
                }
                applyExternalReloadOnMain(diskContent)
            }
        }
    }

    fun resolveKeepLocalVersion() {
        if (!isLoaded) return
        val snapshot = textFieldState.text.toString()
        viewModelScope.launch {
            persistSnapshot(candidate = snapshot, forceOverwrite = true)
        }
    }

    fun discardAndClose() {
        isDiscarded = true
        _uiState.update { it.copy(externalChange = null) }
        _events.tryEmit(EditorEvent.Close)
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

    private fun observeExternalChanges() {
        viewModelScope.launch {
            externalChanges
                .filter { it.vaultId == vaultId && currentPath in it.paths }
                .conflate()
                .collect {
                    if (!loadedSignal.await()) return@collect
                    handleExternalChange()
                }
        }
    }

    private fun observeSyncState() {
        viewModelScope.launch {
            syncStateFlow.collect { syncState ->
                isCoordinatorSyncing = syncState is VaultSyncState.Syncing
                _uiState.update { it.copy(isSyncing = isCoordinatorSyncing || isSyncRequestActive) }
            }
        }
    }

    private fun loadNote() {
        viewModelScope.launch {
            try {
                val content = gateway.readNote(vaultId, currentPath)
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
                loadedSignal.complete(true)
                startAutosaveObserver()
            } catch (e: CancellationException) {
                loadedSignal.complete(false)
                throw e
            } catch (e: Exception) {
                loadedSignal.complete(false)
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
                    val nextState = if (current == lastSavedContent && _uiState.value.externalChange == null) {
                        EditorSaveState.SAVED
                    } else {
                        EditorSaveState.DIRTY
                    }
                    if (_uiState.value.saveState != EditorSaveState.SAVING) {
                        _uiState.update { it.copy(saveState = nextState) }
                    }
                }
                .debounce(AUTOSAVE_DEBOUNCE_MILLIS.milliseconds)
                .collect { latest ->
                    if (_uiState.value.externalChange == null) {
                        persistSnapshot(candidate = latest, forceOverwrite = false)
                    }
                }
        }
    }

    private suspend fun handleExternalChange() {
        if (isDiscarded) return
        saveMutex.withLock {
            if (!isLoaded || isDiscarded) return@withLock

            val diskContent = try {
                gateway.readNoteOrNull(vaultId, currentPath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock
            }

            if (diskContent == null) {
                _uiState.update { it.copy(externalChange = ExternalFileChange.DeletedOnDisk) }
                return@withLock
            }

            val currentText = withContext(dispatchers.main) { textFieldState.text.toString() }
            if (diskContent == currentText) {
                lastSavedContent = diskContent
                _uiState.update {
                    it.copy(
                        externalChange = null,
                        saveState = EditorSaveState.SAVED,
                    )
                }
                return@withLock
            }

            if (diskContent == lastSavedContent) {
                if (_uiState.value.externalChange != null) {
                    _uiState.update { it.copy(externalChange = null) }
                }
                return@withLock
            }

            val isClean = currentText == lastSavedContent &&
                _uiState.value.saveState != EditorSaveState.ERROR &&
                _uiState.value.externalChange == null

            if (isClean) {
                val reloaded = applyExternalReloadOnMain(diskContent, requireStillClean = true)
                if (reloaded) {
                    _events.tryEmit(EditorEvent.ReloadedFromSync)
                    return@withLock
                }
            }

            _uiState.update {
                it.copy(
                    externalChange = ExternalFileChange.ModifiedOnDisk(
                        diskContent = diskContent,
                        hasGitConflictMarkers = ConflictParser.hasConflictMarkers(diskContent),
                    ),
                )
            }
        }
    }

    private suspend fun applyExternalReloadOnMain(
        diskContent: String,
        requireStillClean: Boolean = false,
    ): Boolean = withContext(dispatchers.main) {
        if (requireStillClean && textFieldState.text.toString() != lastSavedContent) {
            return@withContext false
        }
        lastSavedContent = diskContent
        textFieldState.edit {
            val previousSelection = selection
            replace(0, length, diskContent)
            val clampedStart = previousSelection.start.coerceIn(0, length)
            val clampedEnd = previousSelection.end.coerceIn(0, length)
            selection = TextRange(clampedStart, clampedEnd)
        }
        textFieldState.undoState.clearHistory()
        _uiState.update {
            it.copy(
                externalChange = null,
                saveState = EditorSaveState.SAVED,
            )
        }
        true
    }

    private suspend fun persistSnapshot(
        candidate: String,
        forceOverwrite: Boolean,
    ) {
        withContext(NonCancellable) {
            saveMutex.withLock {
                if (!isLoaded || isDiscarded) return@withLock
                if (!forceOverwrite && !isCleared && _uiState.value.externalChange != null) {
                    return@withLock
                }

                val textToSave = if (isCleared) {
                    clearedSnapshot ?: candidate
                } else {
                    withContext(dispatchers.main) { textFieldState.text.toString() }
                }

                if (!forceOverwrite && textToSave == lastSavedContent) {
                    if (_uiState.value.saveState != EditorSaveState.SAVED) {
                        _uiState.update { it.copy(saveState = EditorSaveState.SAVED) }
                    }
                    return@withLock
                }

                val expectedBase = if (forceOverwrite) null else lastSavedContent
                _uiState.update { it.copy(saveState = EditorSaveState.SAVING) }

                try {
                    when (val result = gateway.saveNoteGuarded(vaultId, currentPath, textToSave, expectedBase)) {
                        is SaveNoteResult.Saved -> {
                            lastSavedContent = textToSave
                            val stillDirty = if (isCleared) {
                                clearedSnapshot != textToSave
                            } else {
                                withContext(dispatchers.main) { textFieldState.text.toString() != textToSave }
                            }
                            _uiState.update {
                                it.copy(
                                    externalChange = null,
                                    saveState = if (stillDirty) EditorSaveState.DIRTY else EditorSaveState.SAVED,
                                )
                            }
                        }

                        is SaveNoteResult.Conflict -> {
                            handleSaveConflict(
                                textToSave = textToSave,
                                change = ExternalFileChange.ModifiedOnDisk(
                                    diskContent = result.diskContent,
                                    hasGitConflictMarkers = ConflictParser.hasConflictMarkers(result.diskContent),
                                ),
                            )
                        }

                        SaveNoteResult.DeletedExternally -> {
                            handleSaveConflict(
                                textToSave = textToSave,
                                change = ExternalFileChange.DeletedOnDisk,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _uiState.update { it.copy(saveState = EditorSaveState.ERROR) }
                }
            }
        }
    }

    private suspend fun handleSaveConflict(
        textToSave: String,
        change: ExternalFileChange,
    ) {
        if (isDiscarded) return
        if (isCleared) {
            val finalText = clearedSnapshot ?: textToSave
            if (runCatching { gateway.saveConflictCopy(vaultId, currentPath, finalText) }.isSuccess) {
                lastSavedContent = finalText
            }
            return
        }
        _uiState.update {
            it.copy(
                saveState = EditorSaveState.DIRTY,
                externalChange = change,
            )
        }
    }

    private fun shouldRenameFor(rawTitle: String): Boolean {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) return false
        return trimmed != currentPath.nameWithoutExtension
    }

    private suspend fun applyTitleRenameLocked(rawTitle: String) {
        if (!isLoaded || isDiscarded || _uiState.value.externalChange != null) return
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) {
            if ((!isNewNote || hasRenamed) && !isCleared) {
                syncTitleFieldOnMain(currentPath.nameWithoutExtension)
            }
            return
        }
        if (trimmed == currentPath.nameWithoutExtension) return

        try {
            val renamed = gateway.renameNoteByTitle(vaultId, currentPath, trimmed)
            currentPath = renamed
            currentPathFlow.value = renamed
            hasRenamed = true
            _uiState.update { it.copy(notePath = renamed, isNewNote = false) }
            if (!isCleared && renamed.nameWithoutExtension != rawTitle) {
                syncTitleFieldOnMain(renamed.nameWithoutExtension)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isCleared) {
                syncTitleFieldOnMain(if (isNewNote && !hasRenamed) "" else currentPath.nameWithoutExtension)
                _events.tryEmit(EditorEvent.ShowMessage(e.message ?: "Failed to rename note"))
            }
        }
    }

    private suspend fun syncTitleFieldOnMain(text: String) = withContext(dispatchers.main) {
        if (titleFieldState.text.toString() != text) {
            titleFieldState.setTextAndPlaceCursorAtEnd(text)
        }
    }

    fun flushOnExit() {
        if (!isLoaded || isDiscarded || isCleared) return
        isCleared = true
        val snapshot = textFieldState.text.toString()
        val titleSnapshot = titleFieldState.text.toString()
        clearedSnapshot = snapshot
        clearedTitleSnapshot = titleSnapshot

        if (isNewNote && !hasRenamed && titleSnapshot.isBlank() && snapshot.isEmpty() && lastSavedContent.isEmpty()) {
            appScope.launch {
                saveMutex.withLock {
                    runCatching { gateway.deleteNote(vaultId, currentPath) }
                }
            }
            return
        }

        val needsBodySave = snapshot != lastSavedContent
        val needsRename = shouldRenameFor(titleSnapshot) && _uiState.value.externalChange == null
        if (!needsBodySave && !needsRename) return

        appScope.launch {
            if (needsBodySave) {
                persistSnapshot(candidate = snapshot, forceOverwrite = false)
            }
            val finalTitle = clearedTitleSnapshot ?: titleSnapshot
            if (shouldRenameFor(finalTitle) && _uiState.value.externalChange == null) {
                saveMutex.withLock { applyTitleRenameLocked(finalTitle) }
            }
        }
    }

    override fun onCleared() {
        flushOnExit()
        isCleared = true
    }

    private companion object {
        const val AUTOSAVE_DEBOUNCE_MILLIS = 700L
        const val WIKILINK_SUGGESTION_DEBOUNCE_MILLIS = 150L
        const val WIKILINK_SUGGESTION_LIMIT = 12
    }
}
