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
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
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

data class WorkspaceHeaderState(
    val isInitialized: Boolean = false,
    val vaults: List<VaultConfig> = emptyList(),
    val activeVault: VaultConfig? = null,
    val currentFolder: String = "",
    val selectedTag: String? = null,
    val openTaskCount: Int = 0,
    val isIndexing: Boolean = false,
    val isPullRefreshing: Boolean = false,
    val syncState: VaultSyncState = VaultSyncState.Idle,
    val lastSyncedAtEpochMillis: Long? = null,
    val hasPendingChanges: Boolean = false,
)

data class FilesTabUiState(
    val isInitialized: Boolean = false,
    val activeVaultId: String? = null,
    val vaultName: String = "",
    val currentFolder: String = "",
    val folders: List<FolderRow> = emptyList(),
    val favoriteNotes: List<NoteEntity> = emptyList(),
    val favoritePaths: Set<String> = emptySet(),
    val notes: List<NoteEntity> = emptyList(),
    val attachments: List<AttachmentRow> = emptyList(),
    val totalNoteCount: Int = 0,
    val isIndexing: Boolean = false,
    val isPullRefreshing: Boolean = false,
) {
    val isInArchive: Boolean
        get() = NoteService.isArchivedPath(currentFolder)
}

data class TasksTabUiState(
    val tasks: List<TaskItem> = emptyList(),
    val openCount: Int = 0,
    val showCompleted: Boolean = false,
)

data class TagsTabUiState(
    val tags: List<TagCount> = emptyList(),
    val selectedTag: String? = null,
    val notesForSelectedTag: List<NoteEntity> = emptyList(),
)

sealed interface WorkspaceEvent {
    data class OpenNote(val vaultId: String, val notePath: String, val isNew: Boolean = false) : WorkspaceEvent
    data class ShowMessage(val message: String) : WorkspaceEvent
    data class NoteArchived(val vaultId: String, val archivedPath: VaultPath) : WorkspaceEvent
}

internal interface WorkspaceDataSource {
    fun observeNotesInFolder(vaultId: String, folderPath: String): Flow<List<NoteEntity>>
    fun observeFolderNoteCounts(vaultId: String): Flow<List<FolderNoteCount>>
    fun observeNotesByPaths(vaultId: String, paths: List<String>): Flow<List<NoteEntity>>
    fun searchNotesFts(vaultId: String, ftsQuery: String, tag: String?): Flow<List<NoteEntity>>
    fun filterNotesByTag(vaultId: String, tag: String?): Flow<List<NoteEntity>>
    fun observeTasks(vaultId: String, includeCompleted: Boolean): Flow<List<TaskItem>>
    fun observeOpenTaskCount(vaultId: String): Flow<Int>
    fun observeTagCounts(vaultId: String): Flow<List<TagCount>>
    fun observeNotesByTag(vaultId: String, tag: String): Flow<List<NoteEntity>>
    suspend fun listDirectEntries(vaultRoot: File, folderPath: String): VaultDirectEntries
    suspend fun readShowUnsupportedFiles(vaultRoot: File): Boolean
    suspend fun readBookmarkedPaths(vaultRoot: File): Set<String>
    val vaultMutations: Flow<VaultMutation>
    suspend fun syncVaultIndex(vaultId: String, vaultRoot: File)
}

private class DefaultWorkspaceDataSource(
    private val noteDao: NoteDao,
    private val taskDao: TaskDao,
    private val graphDao: GraphDao,
    private val storage: VaultStorage,
    private val noteConfigStore: NoteConfigStore,
    private val lockManager: VaultLockManager,
    private val indexer: VaultIndexer,
) : WorkspaceDataSource {
    override fun observeNotesInFolder(vaultId: String, folderPath: String): Flow<List<NoteEntity>> =
        noteDao.observeNotesInFolder(vaultId, folderPath)

    override fun observeFolderNoteCounts(vaultId: String): Flow<List<FolderNoteCount>> =
        noteDao.observeFolderNoteCounts(vaultId)

    override fun observeNotesByPaths(vaultId: String, paths: List<String>): Flow<List<NoteEntity>> =
        noteDao.observeNotesByPaths(vaultId, paths)

    override fun searchNotesFts(vaultId: String, ftsQuery: String, tag: String?): Flow<List<NoteEntity>> =
        noteDao.searchFts(vaultId, ftsQuery, tag = tag)

    override fun filterNotesByTag(vaultId: String, tag: String?): Flow<List<NoteEntity>> =
        noteDao.filterNotes(vaultId, tag = tag)

    override fun observeTasks(vaultId: String, includeCompleted: Boolean): Flow<List<TaskItem>> =
        taskDao.observeTasks(
            vaultId = vaultId,
            includeCompleted = includeCompleted,
            excludePrefix = NoteService.ARCHIVE_FOLDER,
        )

    override fun observeOpenTaskCount(vaultId: String): Flow<Int> =
        taskDao.observeOpenTaskCount(vaultId, excludePrefix = NoteService.ARCHIVE_FOLDER)

    override fun observeTagCounts(vaultId: String): Flow<List<TagCount>> =
        graphDao.observeTagCounts(vaultId, excludePrefix = NoteService.ARCHIVE_FOLDER)

    override fun observeNotesByTag(vaultId: String, tag: String): Flow<List<NoteEntity>> =
        graphDao.observeNotesByTag(vaultId, tag, excludePrefix = NoteService.ARCHIVE_FOLDER)

    override suspend fun listDirectEntries(vaultRoot: File, folderPath: String): VaultDirectEntries =
        storage.listDirectEntries(vaultRoot, folderPath)

    override suspend fun readShowUnsupportedFiles(vaultRoot: File): Boolean =
        noteConfigStore.readAppConfig(vaultRoot).showUnsupportedFiles

    override suspend fun readBookmarkedPaths(vaultRoot: File): Set<String> =
        noteConfigStore.readBookmarkedPaths(vaultRoot)

    override val vaultMutations: Flow<VaultMutation>
        get() = lockManager.mutations

    override suspend fun syncVaultIndex(vaultId: String, vaultRoot: File) {
        indexer.syncWithDisk(vaultId, vaultRoot)
    }
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class WorkspaceViewModel internal constructor(
    private val vaultRegistry: VaultRegistryStore,
    private val dataSource: WorkspaceDataSource,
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
        dataSource = DefaultWorkspaceDataSource(
            noteDao = noteDao,
            taskDao = taskDao,
            graphDao = graphDao,
            storage = storage,
            noteConfigStore = noteConfigStore,
            lockManager = lockManager,
            indexer = indexer,
        ),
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
            dataSource.observeFolderNoteCounts(vault.id)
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
                dataSource.observeNotesInFolder(vault.id, folder)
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
                dataSource.vaultMutations
                    .filter { it.vaultId == vault.id && it.kind != VaultMutationKind.CONTENT }
                    .map { },
                syncCoordinator.externalChanges.filter { it.vaultId == vault.id }.map { },
            )
            triggers.mapLatest {
                val entries = dataSource.listDirectEntries(vault.rootDir, folder)
                val showUnsupported = dataSource.readShowUnsupportedFiles(vault.rootDir)
                val bookmarks = dataSource.readBookmarkedPaths(vault.rootDir)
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
                dataSource.observeNotesByPaths(vaultId, activePaths)
            }
        }

    private val openTaskCountFlow = activeVaultByIdFlow.flatMapLatest { vault ->
        if (vault == null) flowOf(0) else dataSource.observeOpenTaskCount(vault.id).distinctUntilChanged()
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

    val headerState: StateFlow<WorkspaceHeaderState> = combine(
        vaultRegistry.state,
        combine(currentFolder, selectedTag, openTaskCountFlow, isIndexing) { folder, tag, openTasks, indexing ->
            HeaderNavMeta(folder, tag, openTasks, indexing)
        },
        syncOverviewFlow,
    ) { registry, navMeta, syncOverview ->
        WorkspaceHeaderState(
            isInitialized = true,
            vaults = registry.vaults,
            activeVault = registry.activeVault,
            currentFolder = navMeta.folder,
            selectedTag = navMeta.selectedTag,
            openTaskCount = navMeta.openTaskCount,
            isIndexing = navMeta.isIndexing,
            isPullRefreshing = syncOverview.isPullRefreshing,
            syncState = syncOverview.state,
            lastSyncedAtEpochMillis = syncOverview.lastSyncedAtEpochMillis,
            hasPendingChanges = syncOverview.hasPendingChanges,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = WorkspaceHeaderState(),
    )

    val filesState: StateFlow<FilesTabUiState> = combine(
        activeVaultFlow,
        listingFlow,
        favoriteNotesFlow,
        isIndexing,
        isPullRefreshing,
    ) { activeVault, snapshot, favorites, indexing, pulling ->
        val activeVaultId = activeVault?.id
        val isListingPending = activeVaultId != null && snapshot.vaultId != activeVaultId
        val matched = snapshot.takeIf { !isListingPending }
        FilesTabUiState(
            isInitialized = true,
            activeVaultId = activeVaultId,
            vaultName = activeVault?.name.orEmpty(),
            currentFolder = matched?.folder.orEmpty(),
            folders = matched?.folders.orEmpty(),
            favoriteNotes = if (isListingPending) emptyList() else favorites,
            favoritePaths = matched?.favoritePaths.orEmpty(),
            notes = matched?.notes.orEmpty(),
            attachments = matched?.attachments.orEmpty(),
            totalNoteCount = matched?.totalNoteCount ?: 0,
            isIndexing = indexing || isListingPending,
            isPullRefreshing = pulling,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = FilesTabUiState(),
    )

    val tasksState: StateFlow<TasksTabUiState> = combine(
        activeVaultByIdFlow,
        showCompletedTasks,
    ) { vault, includeCompleted ->
        vault to includeCompleted
    }.flatMapLatest { (vault, includeCompleted) ->
        if (vault == null) {
            flowOf(TasksTabUiState(showCompleted = includeCompleted))
        } else {
            dataSource.observeTasks(vault.id, includeCompleted).map { tasks ->
                TasksTabUiState(
                    tasks = tasks,
                    openCount = tasks.count { !it.isCompleted },
                    showCompleted = includeCompleted,
                )
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TasksTabUiState(),
    )

    val tagsState: StateFlow<TagsTabUiState> = combine(
        activeVaultByIdFlow,
        selectedTag,
    ) { vault, tag ->
        vault to tag
    }.flatMapLatest { (vault, tag) ->
        if (vault == null) {
            flowOf(TagsTabUiState())
        } else {
            val tagNotesFlow = if (tag == null) flowOf(emptyList()) else dataSource.observeNotesByTag(vault.id, tag)
            combine(dataSource.observeTagCounts(vault.id), tagNotesFlow) { counts, notes ->
                TagsTabUiState(tags = counts, selectedTag = tag, notesForSelectedTag = notes)
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TagsTabUiState(),
    )

    val searchUiState: StateFlow<SearchUiState> = combine(
        activeVaultByIdFlow,
        searchQuery
            .debounce { if (it.isBlank()) 0L else SEARCH_DEBOUNCE_MILLIS }
            .distinctUntilChanged(),
        searchTag,
    ) { vault, query, tag ->
        Triple(vault, query, tag)
    }.flatMapLatest { (vault, query, tag) ->
        if (vault == null) {
            flowOf(SearchUiState(query = query, selectedTag = tag))
        } else {
            val fts = FtsQueryBuilder.buildPrefixQuery(query)
            val hitsFlow = when {
                fts != null -> dataSource.searchNotesFts(vault.id, fts, tag)
                tag != null -> dataSource.filterNotesByTag(vault.id, tag)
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
        val vault = headerState.value.activeVault ?: return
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
        val vault = headerState.value.activeVault ?: return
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
        val vault = headerState.value.activeVault ?: return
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
        val targetPath = NoteService.resolveRenameTarget(note.folderPath, newName)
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
        val vault = headerState.value.activeVault ?: return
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
        val vault = headerState.value.activeVault ?: return
        viewModelScope.launch {
            handleSyncResult(syncCoordinator.sync(vault.id), explicitMessage = false)
        }
    }

    fun syncWithMessage(commitMessage: String) {
        val vault = headerState.value.activeVault ?: return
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
        val vault = headerState.value.activeVault ?: return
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
            dataSource.syncVaultIndex(vault.id, vault.rootDir)
            diskRefreshTick.update { it + 1 }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _events.trySend(WorkspaceEvent.ShowMessage(e.message ?: "Failed to index vault"))
        } finally {
            isIndexing.value = false
        }
    }

    private data class HeaderNavMeta(
        val folder: String,
        val selectedTag: String?,
        val openTaskCount: Int,
        val isIndexing: Boolean,
    )

    private companion object {
        const val SEARCH_DEBOUNCE_MILLIS = 200L
    }
}

private val SUPPORTED_ATTACHMENT_EXTENSIONS = setOf(
    "canvas", "base", "pdf",
    "png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "avif",
    "mp3", "wav", "m4a", "ogg", "flac", "3gp",
    "mp4", "webm", "mov", "mkv", "ogv",
)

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
