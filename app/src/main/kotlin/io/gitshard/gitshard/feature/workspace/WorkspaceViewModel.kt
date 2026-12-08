package io.gitshard.gitshard.feature.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.core.VaultMutation
import io.gitshard.gitshard.core.VaultMutationKind
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.NoteService
import io.gitshard.gitshard.data.VaultDirectEntries
import io.gitshard.gitshard.data.VaultFileEntry
import io.gitshard.gitshard.data.VaultIndexer
import io.gitshard.gitshard.data.VaultStorage
import io.gitshard.gitshard.data.db.FtsQueryBuilder
import io.gitshard.gitshard.data.db.dao.FolderNoteCount
import io.gitshard.gitshard.data.db.dao.GraphDao
import io.gitshard.gitshard.data.db.dao.NoteDao
import io.gitshard.gitshard.data.db.dao.TagCount
import io.gitshard.gitshard.data.db.dao.TaskDao
import io.gitshard.gitshard.data.db.dao.TaskItem
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.data.prefs.NoteConfigStore
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.data.sync.VaultSyncCoordinator
import io.gitshard.gitshard.data.sync.VaultSyncState
import io.gitshard.gitshard.git.SyncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

enum class WorkspaceTab {
    FILES,
    TASKS,
    TAGS,
}

data class FolderRow(
    val name: String,
    val fullPath: String,
    val noteCount: Int,
    val isArchive: Boolean = false,
)

data class AttachmentRow(
    val path: VaultPath,
    val name: String,
    val extension: String,
    val fileSize: Long,
)

data class SearchUiState(
    val query: String = "",
    val selectedTag: String? = null,
    val results: List<NoteEntity> = emptyList(),
)

data class WorkspaceUiState(
    val isInitialized: Boolean = false,
    val vaults: List<VaultConfig> = emptyList(),
    val activeVault: VaultConfig? = null,
    val currentFolder: String = "",
    val folders: List<FolderRow> = emptyList(),
    val favoriteNotes: List<NoteEntity> = emptyList(),
    val favoritePaths: Set<String> = emptySet(),
    val notes: List<NoteEntity> = emptyList(),
    val attachments: List<AttachmentRow> = emptyList(),
    val tasks: List<TaskItem> = emptyList(),
    val openTaskCount: Int = 0,
    val showCompletedTasks: Boolean = false,
    val tags: List<TagCount> = emptyList(),
    val selectedTag: String? = null,
    val notesForSelectedTag: List<NoteEntity> = emptyList(),
    val totalNoteCount: Int = 0,
    val isIndexing: Boolean = false,
    val isPullRefreshing: Boolean = false,
    val syncState: VaultSyncState = VaultSyncState.Idle,
    val lastSyncedAtEpochMillis: Long? = null,
    val hasPendingChanges: Boolean = false,
) {
    val isInArchive: Boolean
        get() = NoteService.isArchivedPath(currentFolder)
}

sealed interface WorkspaceEvent {
    data class OpenNote(val vaultId: String, val notePath: String, val isNew: Boolean = false) : WorkspaceEvent
    data class ShowMessage(val message: String) : WorkspaceEvent
    data class NoteArchived(val vaultId: String, val archivedPath: VaultPath) : WorkspaceEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceViewModel internal constructor(
    private val vaultRegistry: VaultRegistryStore,
    private val observeNotesInFolder: (vaultId: String, folderPath: String) -> Flow<List<NoteEntity>>,
    private val observeFolderNoteCounts: (vaultId: String) -> Flow<List<FolderNoteCount>>,
    private val observeNotesByPaths: (vaultId: String, paths: List<String>) -> Flow<List<NoteEntity>>,
    private val searchNotesFts: (vaultId: String, ftsQuery: String, tag: String?) -> Flow<List<NoteEntity>>,
    private val filterNotesByTag: (vaultId: String, tag: String?) -> Flow<List<NoteEntity>>,
    private val observeTasks: (vaultId: String, includeCompleted: Boolean) -> Flow<List<TaskItem>>,
    private val observeTagCounts: (vaultId: String) -> Flow<List<TagCount>>,
    private val observeNotesByTag: (vaultId: String, tag: String) -> Flow<List<NoteEntity>>,
    private val listDirectEntries: suspend (vaultRoot: File, folderPath: String) -> VaultDirectEntries,
    private val readShowUnsupportedFiles: suspend (vaultRoot: File) -> Boolean,
    private val readBookmarkedPaths: suspend (vaultRoot: File) -> Set<String>,
    private val vaultMutations: Flow<VaultMutation>,
    private val syncVaultIndex: suspend (vaultId: String, vaultRoot: File) -> Unit,
    private val noteService: NoteService,
    private val syncCoordinator: VaultSyncCoordinator,
    private val dispatchers: AppDispatchers = AppDispatchers(),
) : ViewModel() {

    constructor(
        vaultRegistry: VaultRegistryStore,
        noteDao: NoteDao,
        taskDao: TaskDao,
        graphDao: GraphDao,
        storage: VaultStorage,
        noteConfigStore: NoteConfigStore,
        lockManager: VaultLockManager,
        indexer: VaultIndexer,
        noteService: NoteService,
        syncCoordinator: VaultSyncCoordinator,
        dispatchers: AppDispatchers = AppDispatchers(),
    ) : this(
        vaultRegistry = vaultRegistry,
        observeNotesInFolder = noteDao::observeNotesInFolder,
        observeFolderNoteCounts = noteDao::observeFolderNoteCounts,
        observeNotesByPaths = noteDao::observeNotesByPaths,
        searchNotesFts = { id, q, tag -> noteDao.searchFts(id, q, tag = tag) },
        filterNotesByTag = { id, tag -> noteDao.filterNotes(id, tag = tag) },
        observeTasks = { id, includeCompleted -> taskDao.observeTasks(id, includeCompleted = includeCompleted) },
        observeTagCounts = graphDao::observeTagCounts,
        observeNotesByTag = graphDao::observeNotesByTag,
        listDirectEntries = storage::listDirectEntries,
        readShowUnsupportedFiles = { root -> noteConfigStore.readAppConfig(root).showUnsupportedFiles },
        readBookmarkedPaths = noteConfigStore::readBookmarkedPaths,
        vaultMutations = lockManager.mutations,
        syncVaultIndex = { id, root -> indexer.syncWithDisk(id, root) },
        noteService = noteService,
        syncCoordinator = syncCoordinator,
        dispatchers = dispatchers,
    )

    private data class DiskSnapshot(
        val vaultId: String?,
        val folder: String,
        val entries: VaultDirectEntries,
        val showUnsupportedFiles: Boolean,
        val bookmarkedPaths: Set<String>,
    )

    private data class FolderListingSnapshot(
        val vaultId: String?,
        val folder: String,
        val folders: List<FolderRow>,
        val notes: List<NoteEntity>,
        val attachments: List<AttachmentRow>,
        val favoritePaths: Set<String>,
        val totalNoteCount: Int,
    )

    private data class TasksSnapshot(
        val tasks: List<TaskItem> = emptyList(),
        val openCount: Int = 0,
        val showCompleted: Boolean = false,
    )

    private data class TagsSnapshot(
        val tags: List<TagCount> = emptyList(),
        val selectedTag: String? = null,
        val notes: List<NoteEntity> = emptyList(),
    )

    private data class SyncOverview(
        val state: VaultSyncState = VaultSyncState.Idle,
        val lastSyncedAtEpochMillis: Long? = null,
        val hasPendingChanges: Boolean = false,
        val isPullRefreshing: Boolean = false,
    )

    private val currentFolder = MutableStateFlow("")
    private val showCompletedTasks = MutableStateFlow(false)
    private val selectedTag = MutableStateFlow<String?>(null)
    private val searchQuery = MutableStateFlow("")
    private val searchTag = MutableStateFlow<String?>(null)
    private val isIndexing = MutableStateFlow(false)
    private val isPullRefreshing = MutableStateFlow(false)
    private val diskRefreshTick = MutableStateFlow(0L)
    private val _events = Channel<WorkspaceEvent>(Channel.BUFFERED)
    val events: Flow<WorkspaceEvent> = _events.receiveAsFlow()

    private val activeVaultFlow = vaultRegistry.activeVault
    private val activeVaultByIdFlow = activeVaultFlow.distinctUntilChangedBy { it?.id to it?.rootPath }

    private val folderCountsFlow = activeVaultByIdFlow.flatMapLatest { vault ->
        if (vault == null) {
            flowOf(null to emptyList())
        } else {
            observeFolderNoteCounts(vault.id)
                .distinctUntilChanged()
                .map { vault.id to it }
        }
    }

    private val notesInFolderFlow = combine(activeVaultByIdFlow, currentFolder) { vault, folder ->
        vault to folder
    }
        .distinctUntilChanged()
        .flatMapLatest { (vault, folder) ->
            if (vault == null) {
                flowOf(Triple(null, "", emptyList()))
            } else {
                observeNotesInFolder(vault.id, folder)
                    .distinctUntilChanged()
                    .map { Triple(vault.id, folder, it) }
            }
        }

    private val diskEntriesFlow = combine(
        activeVaultByIdFlow,
        currentFolder,
        diskRefreshTick,
    ) { vault, folder, _ ->
        vault to folder
    }.flatMapLatest { (vault, folder) ->
        if (vault == null) {
            flowOf(
                DiskSnapshot(
                    vaultId = null,
                    folder = "",
                    entries = VaultDirectEntries(),
                    showUnsupportedFiles = false,
                    bookmarkedPaths = emptySet(),
                ),
            )
        } else {
            val triggers = merge(
                flowOf(Unit),
                vaultMutations
                    .filter { it.vaultId == vault.id && it.kind != VaultMutationKind.CONTENT }
                    .map { },
                syncCoordinator.externalChanges.filter { it.vaultId == vault.id }.map { },
            )
            triggers.mapLatest {
                val entries = listDirectEntries(vault.rootDir, folder)
                val showUnsupported = readShowUnsupportedFiles(vault.rootDir)
                val bookmarks = readBookmarkedPaths(vault.rootDir)
                DiskSnapshot(
                    vaultId = vault.id,
                    folder = folder,
                    entries = entries,
                    showUnsupportedFiles = showUnsupported,
                    bookmarkedPaths = bookmarks,
                )
            }
        }
    }

    private val listingFlow = combine(
        folderCountsFlow,
        notesInFolderFlow,
        diskEntriesFlow,
    ) { (countsVaultId, folderCounts), (notesVaultId, notesFolder, directNotes), diskSnapshot ->
        if (countsVaultId != notesVaultId ||
            diskSnapshot.vaultId != notesVaultId ||
            diskSnapshot.folder != notesFolder
        ) {
            return@combine null
        }
        val folders = buildFolderRows(
            folderCounts = folderCounts,
            diskFolderPaths = diskSnapshot.entries.folderPaths,
            currentFolder = notesFolder,
        )
        val attachments = filterAttachments(
            files = diskSnapshot.entries.attachmentFiles,
            showUnsupportedFiles = diskSnapshot.showUnsupportedFiles,
        )
        FolderListingSnapshot(
            vaultId = notesVaultId,
            folder = notesFolder,
            folders = folders,
            notes = directNotes,
            attachments = attachments,
            favoritePaths = diskSnapshot.bookmarkedPaths,
            totalNoteCount = folderCounts.sumOf { it.noteCount },
        )
    }
        .filterNotNull()
        .flowOn(dispatchers.default)
        .shareIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            replay = 1,
        )

    private val favoriteNotesFlow = listingFlow
        .map { it.vaultId to (if (it.folder.isEmpty()) it.favoritePaths else emptySet()) }
        .distinctUntilChanged()
        .flatMapLatest { (vaultId, paths) ->
            val activePaths = paths.filterNot(NoteService::isArchivedPath)
            if (vaultId == null || activePaths.isEmpty()) {
                flowOf(emptyList())
            } else {
                observeNotesByPaths(vaultId, activePaths)
            }
        }

    private val tasksSnapshotFlow = combine(activeVaultByIdFlow, showCompletedTasks) { vault, includeCompleted ->
        vault to includeCompleted
    }.flatMapLatest { (vault, includeCompleted) ->
        if (vault == null) {
            flowOf(TasksSnapshot(showCompleted = includeCompleted))
        } else {
            observeTasks(vault.id, includeCompleted).map { allTasks ->
                val active = allTasks.filterNot { NoteService.isArchivedPath(it.notePath) }
                TasksSnapshot(
                    tasks = active,
                    openCount = active.count { !it.isCompleted },
                    showCompleted = includeCompleted,
                )
            }
        }
    }

    private val tagsSnapshotFlow = combine(activeVaultByIdFlow, selectedTag) { vault, tag ->
        vault to tag
    }.flatMapLatest { (vault, tag) ->
        if (vault == null) {
            flowOf(TagsSnapshot())
        } else {
            val tagNotesFlow = if (tag == null) {
                flowOf(emptyList())
            } else {
                observeNotesByTag(vault.id, tag).map { list ->
                    list.filterNot { NoteService.isArchivedPath(it.path) }
                }
            }
            combine(observeTagCounts(vault.id), tagNotesFlow) { counts, notes ->
                TagsSnapshot(tags = counts, selectedTag = tag, notes = notes)
            }
        }
    }

    private val syncOverviewFlow = combine(
        activeVaultByIdFlow.flatMapLatest { vault ->
            if (vault == null) {
                flowOf(Triple(VaultSyncState.Idle, null, false))
            } else {
                combine(
                    syncCoordinator.observeState(vault.id),
                    syncCoordinator.observeLastSyncedAt(vault.id),
                    syncCoordinator.observeHasPendingChanges(vault.id),
                ) { state, lastSyncedAt, hasPending -> Triple(state, lastSyncedAt, hasPending) }
            }
        },
        isPullRefreshing,
    ) { (state, lastSyncedAt, hasPending), pulling ->
        SyncOverview(state, lastSyncedAt, hasPending, pulling)
    }

    private val filesAndFavoritesFlow = combine(listingFlow, favoriteNotesFlow) { listing, favorites ->
        listing to favorites
    }

    private val tabsContentFlow = combine(tasksSnapshotFlow, tagsSnapshotFlow, isIndexing) { tasks, tags, indexing ->
        Triple(tasks, tags, indexing)
    }

    val uiState: StateFlow<WorkspaceUiState> = combine(
        vaultRegistry.state,
        filesAndFavoritesFlow,
        tabsContentFlow,
        syncOverviewFlow,
    ) { registry, (snapshot, favorites), (tasksSnap, tagsSnap, indexing), syncOverview ->
        val activeVaultId = registry.activeVault?.id
        val isListingPending = activeVaultId != null && snapshot.vaultId != activeVaultId
        val matched = snapshot.takeIf { !isListingPending }
        WorkspaceUiState(
            isInitialized = true,
            vaults = registry.vaults,
            activeVault = registry.activeVault,
            currentFolder = matched?.folder.orEmpty(),
            folders = matched?.folders.orEmpty(),
            favoriteNotes = if (isListingPending) emptyList() else favorites,
            favoritePaths = matched?.favoritePaths.orEmpty(),
            notes = matched?.notes.orEmpty(),
            attachments = matched?.attachments.orEmpty(),
            tasks = tasksSnap.tasks,
            openTaskCount = tasksSnap.openCount,
            showCompletedTasks = tasksSnap.showCompleted,
            tags = tagsSnap.tags,
            selectedTag = tagsSnap.selectedTag,
            notesForSelectedTag = tagsSnap.notes,
            totalNoteCount = matched?.totalNoteCount ?: 0,
            isIndexing = indexing || isListingPending,
            isPullRefreshing = syncOverview.isPullRefreshing,
            syncState = syncOverview.state,
            lastSyncedAtEpochMillis = syncOverview.lastSyncedAtEpochMillis,
            hasPendingChanges = syncOverview.hasPendingChanges,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = WorkspaceUiState(),
    )

    val searchUiState: StateFlow<SearchUiState> = combine(
        activeVaultByIdFlow,
        searchQuery,
        searchTag,
    ) { vault, query, tag ->
        Triple(vault, query, tag)
    }.flatMapLatest { (vault, query, tag) ->
        if (vault == null) {
            flowOf(SearchUiState(query = query, selectedTag = tag))
        } else {
            val fts = FtsQueryBuilder.buildPrefixQuery(query)
            val hitsFlow = when {
                fts != null -> searchNotesFts(vault.id, fts, tag)
                tag != null -> filterNotesByTag(vault.id, tag)
                else -> flowOf(emptyList())
            }
            hitsFlow.map { results ->
                SearchUiState(query = query, selectedTag = tag, results = results)
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SearchUiState(),
    )

    init {
        viewModelScope.launch {
            activeVaultByIdFlow.collectLatest { vault ->
                currentFolder.value = ""
                selectedTag.value = null
                searchQuery.value = ""
                searchTag.value = null
                if (vault != null) {
                    reindexActiveVault(vault)
                    syncCoordinator.refreshRepoStatus(vault.id)
                }
            }
        }
    }

    fun openFolder(folderPath: String) {
        currentFolder.value = folderPath
    }

    fun navigateUpFolder(): Boolean {
        val current = currentFolder.value
        if (current.isEmpty()) return false
        currentFolder.value = current.substringBeforeLast('/', missingDelimiterValue = "")
        return true
    }

    fun selectVault(vaultId: String) {
        viewModelScope.launch {
            vaultRegistry.setActiveVault(vaultId)
        }
    }

    fun createQuickNote() {
        val vault = uiState.value.activeVault ?: return
        val folder = currentFolder.value
            .takeUnless(NoteService::isArchivedPath)
            ?.let(VaultPath::ofOrNull)
        viewModelScope.launch {
            try {
                val createdPath = noteService.createNote(
                    vaultId = vault.id,
                    title = "",
                    folder = folder,
                )
                _events.trySend(WorkspaceEvent.OpenNote(vault.id, createdPath.value, isNew = true))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to create note"))
            }
        }
    }

    fun createFolder(name: String) {
        val vault = uiState.value.activeVault ?: return
        val parent = VaultPath.ofOrNull(currentFolder.value)
        viewModelScope.launch {
            try {
                val created = noteService.createFolder(vault.id, name, parentFolder = parent)
                currentFolder.value = created.value
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to create folder"))
            }
        }
    }

    fun openDailyNote() {
        val vault = uiState.value.activeVault ?: return
        viewModelScope.launch {
            try {
                val result = noteService.openOrCreateDailyNote(vault.id)
                _events.trySend(WorkspaceEvent.OpenNote(vault.id, result.path.value))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to open daily note"))
            }
        }
    }

    fun renameNote(note: NoteEntity, newName: String) {
        val targetPath = resolveRenameTarget(note.folderPath, newName)
        if (targetPath == null) {
            _events.trySend(WorkspaceEvent.ShowMessage("Invalid file name"))
            return
        }
        val from = VaultPath.of(note.path)
        if (from == targetPath) return

        viewModelScope.launch {
            try {
                noteService.renameNote(note.vaultId, from, targetPath)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to rename note"))
            }
        }
    }

    fun archiveNote(note: NoteEntity) {
        viewModelScope.launch {
            try {
                val archivedPath = noteService.archiveNote(note.vaultId, VaultPath.of(note.path))
                _events.trySend(WorkspaceEvent.NoteArchived(note.vaultId, archivedPath))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to archive note"))
            }
        }
    }

    fun restoreNote(vaultId: String, archivedPath: VaultPath) {
        viewModelScope.launch {
            try {
                noteService.restoreNote(vaultId, archivedPath)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to restore note"))
            }
        }
    }

    fun toggleFavorite(note: NoteEntity) {
        viewModelScope.launch {
            try {
                noteService.toggleFavorite(note.vaultId, VaultPath.of(note.path))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to update favorite"))
            }
        }
    }

    fun deleteNote(note: NoteEntity) {
        viewModelScope.launch {
            try {
                noteService.deleteNote(note.vaultId, VaultPath.of(note.path))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to delete note"))
            }
        }
    }

    fun toggleTask(task: TaskItem) {
        viewModelScope.launch {
            try {
                noteService.toggleTask(task.vaultId, VaultPath.of(task.notePath), task.lineNumber)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to update task"))
            }
        }
    }

    fun setShowCompletedTasks(show: Boolean) {
        showCompletedTasks.value = show
    }

    fun selectTag(tag: String?) {
        selectedTag.value = tag
    }

    fun updateSearchQuery(query: String) {
        searchQuery.value = query
    }

    fun toggleSearchTag(tag: String) {
        searchTag.update { if (it == tag) null else tag }
    }

    fun clearSearch() {
        searchQuery.value = ""
        searchTag.value = null
    }

    fun openAttachment(attachment: AttachmentRow) {
        val extLabel = attachment.extension.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: "these"
        _events.trySend(WorkspaceEvent.ShowMessage("Preview for $extLabel files is not supported yet"))
    }

    fun pullToSync() {
        val vault = uiState.value.activeVault ?: return
        if (isPullRefreshing.value) return
        viewModelScope.launch {
            isPullRefreshing.value = true
            try {
                handleSyncResult(syncCoordinator.sync(vault.id), explicitMessage = false)
            } finally {
                isPullRefreshing.value = false
            }
        }
    }

    fun syncNow() {
        val vault = uiState.value.activeVault ?: return
        viewModelScope.launch {
            handleSyncResult(syncCoordinator.sync(vault.id), explicitMessage = false)
        }
    }

    fun syncWithMessage(commitMessage: String) {
        val vault = uiState.value.activeVault ?: return
        val cleaned = commitMessage.trim()
        if (cleaned.isEmpty()) {
            _events.trySend(WorkspaceEvent.ShowMessage("Enter a commit message"))
            return
        }
        viewModelScope.launch {
            handleSyncResult(syncCoordinator.sync(vault.id, commitMessage = cleaned), explicitMessage = true)
        }
    }

    fun clearLockAndSync() {
        val vault = uiState.value.activeVault ?: return
        viewModelScope.launch {
            handleSyncResult(syncCoordinator.clearStaleLockAndSync(vault.id), explicitMessage = false)
        }
    }

    private fun handleSyncResult(result: SyncResult, explicitMessage: Boolean) {
        when (result) {
            is SyncResult.Error -> _events.trySend(WorkspaceEvent.ShowMessage(result.message))
            is SyncResult.Conflicts -> _events.trySend(
                WorkspaceEvent.ShowMessage("Sync conflicts in ${result.paths.size} file(s)"),
            )
            SyncResult.UpToDate -> if (explicitMessage) {
                _events.trySend(WorkspaceEvent.ShowMessage("Nothing to commit"))
            }
            is SyncResult.Synced -> if (explicitMessage) {
                _events.trySend(WorkspaceEvent.ShowMessage("Changes committed and synced"))
            }
        }
    }

    private suspend fun reindexActiveVault(vault: VaultConfig) {
        isIndexing.value = true
        try {
            syncVaultIndex(vault.id, vault.rootDir)
            diskRefreshTick.update { it + 1 }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to index vault"))
        } finally {
            isIndexing.value = false
        }
    }
}

private val ILLEGAL_RENAME_CHARS = Regex("""[/\\:*?"<>|\r\n\t]""")

private val SUPPORTED_ATTACHMENT_EXTENSIONS = setOf(
    "canvas", "base", "pdf",
    "png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "avif",
    "mp3", "wav", "m4a", "ogg", "flac", "3gp",
    "mp4", "webm", "mov", "mkv", "ogv",
)

internal fun resolveRenameTarget(folderPath: String, rawNewName: String): VaultPath? {
    val trimmed = rawNewName.trim()
    val withoutExt = if (trimmed.endsWith(".md", ignoreCase = true)) trimmed.dropLast(3) else trimmed
    val cleaned = withoutExt.trim()
    if (cleaned.isEmpty() || cleaned.startsWith('.') || ILLEGAL_RENAME_CHARS.containsMatchIn(cleaned)) {
        return null
    }
    val rawPath = if (folderPath.isEmpty()) "$cleaned.md" else "$folderPath/$cleaned.md"
    val candidate = VaultPath.ofOrNull(rawPath) ?: return null
    return candidate.takeUnless { it.isHidden }
}

internal fun buildFolderRows(
    folderCounts: List<FolderNoteCount>,
    diskFolderPaths: List<String>,
    currentFolder: String,
): List<FolderRow> {
    val prefix = if (currentFolder.isEmpty()) "" else "$currentFolder/"
    val childFolderCounts = LinkedHashMap<String, Int>()

    for (folderPath in diskFolderPaths) {
        val directChild = extractDirectChildFolder(folderPath, prefix) ?: continue
        childFolderCounts.putIfAbsent(directChild, 0)
    }

    for ((folderPath, noteCount) in folderCounts) {
        val directChild = extractDirectChildFolder(folderPath, prefix) ?: continue
        childFolderCounts[directChild] = (childFolderCounts[directChild] ?: 0) + noteCount
    }

    return childFolderCounts.entries
        .map { (fullPath, count) ->
            val isArchive = currentFolder.isEmpty() && fullPath == NoteService.ARCHIVE_FOLDER
            FolderRow(
                name = fullPath.substringAfterLast('/'),
                fullPath = fullPath,
                noteCount = count,
                isArchive = isArchive,
            )
        }
        .filterNot { it.isArchive && it.noteCount == 0 }
        .sortedWith(compareBy<FolderRow> { it.isArchive }.thenBy { it.name.lowercase() })
}

private fun extractDirectChildFolder(folderPath: String, prefix: String): String? = when {
    prefix.isEmpty() && folderPath.isNotEmpty() -> folderPath.substringBefore('/')
    prefix.isNotEmpty() && folderPath.startsWith(prefix) -> {
        val remainder = folderPath.removePrefix(prefix)
        if (remainder.isEmpty()) null else "$prefix${remainder.substringBefore('/')}"
    }
    else -> null
}

internal fun filterAttachments(
    files: List<VaultFileEntry>,
    showUnsupportedFiles: Boolean,
): List<AttachmentRow> = files
    .asSequence()
    .filter { entry ->
        showUnsupportedFiles || entry.path.extension in SUPPORTED_ATTACHMENT_EXTENSIONS
    }
    .map { entry ->
        AttachmentRow(
            path = entry.path,
            name = entry.path.name,
            extension = entry.path.extension,
            fileSize = entry.fileSize,
        )
    }
    .toList()
