package io.gitshard.gitshard.feature.files

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.NoteService
import io.gitshard.gitshard.data.VaultIndexer
import io.gitshard.gitshard.data.db.dao.NoteDao
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.data.sync.VaultSyncCoordinator
import io.gitshard.gitshard.data.sync.VaultSyncState
import io.gitshard.gitshard.git.SyncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class FolderRow(
    val name: String,
    val fullPath: String,
    val noteCount: Int,
)

data class FolderListing(
    val folders: List<FolderRow>,
    val notes: List<NoteEntity>,
)

data class FileTreeUiState(
    val isInitialized: Boolean = false,
    val vaults: List<VaultConfig> = emptyList(),
    val activeVault: VaultConfig? = null,
    val currentFolder: String = "",
    val folders: List<FolderRow> = emptyList(),
    val notes: List<NoteEntity> = emptyList(),
    val totalNoteCount: Int = 0,
    val isIndexing: Boolean = false,
    val syncState: VaultSyncState = VaultSyncState.Idle,
)

sealed interface FileTreeEvent {
    data class OpenNote(val vaultId: String, val notePath: String) : FileTreeEvent
    data class ShowMessage(val message: String) : FileTreeEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
class FileTreeViewModel(
    private val vaultRegistry: VaultRegistryStore,
    private val noteDao: NoteDao,
    private val indexer: VaultIndexer,
    private val noteService: NoteService,
    private val syncCoordinator: VaultSyncCoordinator,
) : ViewModel() {

    private val currentFolder = MutableStateFlow("")
    private val isIndexing = MutableStateFlow(false)
    private val _events = MutableSharedFlow<FileTreeEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<FileTreeEvent> = _events.asSharedFlow()

    private val activeVaultFlow = vaultRegistry.activeVault

    private val notesFlow = activeVaultFlow.flatMapLatest { vault ->
        if (vault == null) flowOf(emptyList()) else noteDao.observeAllNotes(vault.id)
    }

    private val syncStateFlow = activeVaultFlow.flatMapLatest { vault ->
        if (vault == null) flowOf(VaultSyncState.Idle) else syncCoordinator.observeState(vault.id)
    }

    val uiState: StateFlow<FileTreeUiState> = combine(
        vaultRegistry.state,
        currentFolder,
        notesFlow,
        isIndexing,
        syncStateFlow,
    ) { registry, folder, allNotes, indexing, syncState ->
        val listing = buildFolderListing(allNotes, folder)
        FileTreeUiState(
            isInitialized = true,
            vaults = registry.vaults,
            activeVault = registry.activeVault,
            currentFolder = folder,
            folders = listing.folders,
            notes = listing.notes,
            totalNoteCount = allNotes.size,
            isIndexing = indexing,
            syncState = syncState,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = FileTreeUiState(),
    )

    init {
        viewModelScope.launch {
            activeVaultFlow
                .distinctUntilChangedBy { it?.id }
                .collectLatest { vault ->
                    currentFolder.value = ""
                    if (vault != null) {
                        reindexActiveVault(vault)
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

    fun createNote(title: String) {
        val vault = uiState.value.activeVault ?: return
        val folder = VaultPath.ofOrNull(currentFolder.value)
        viewModelScope.launch {
            try {
                val createdPath = noteService.createNote(
                    vaultId = vault.id,
                    title = title,
                    folder = folder,
                )
                _events.tryEmit(FileTreeEvent.OpenNote(vault.id, createdPath.value))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.tryEmit(FileTreeEvent.ShowMessage(e.message ?: "Failed to create note"))
            }
        }
    }

    fun openDailyNote() {
        val vault = uiState.value.activeVault ?: return
        viewModelScope.launch {
            try {
                val result = noteService.openOrCreateDailyNote(vault.id)
                _events.tryEmit(FileTreeEvent.OpenNote(vault.id, result.path.value))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.tryEmit(FileTreeEvent.ShowMessage(e.message ?: "Failed to open daily note"))
            }
        }
    }

    fun renameNote(note: NoteEntity, newName: String) {
        val targetPath = resolveRenameTarget(note.folderPath, newName)
        if (targetPath == null) {
            _events.tryEmit(FileTreeEvent.ShowMessage("Invalid file name"))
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
                _events.tryEmit(FileTreeEvent.ShowMessage(e.message ?: "Failed to rename note"))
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
                _events.tryEmit(FileTreeEvent.ShowMessage(e.message ?: "Failed to delete note"))
            }
        }
    }

    fun syncNow() {
        val vault = uiState.value.activeVault ?: return
        viewModelScope.launch {
            when (val result = syncCoordinator.sync(vault.id)) {
                is SyncResult.Error -> _events.tryEmit(FileTreeEvent.ShowMessage(result.message))
                is SyncResult.Conflicts -> _events.tryEmit(
                    FileTreeEvent.ShowMessage("Sync conflicts in ${result.paths.size} file(s)"),
                )
                SyncResult.UpToDate,
                is SyncResult.Synced,
                    -> Unit
            }
        }
    }

    private suspend fun reindexActiveVault(vault: VaultConfig) {
        isIndexing.value = true
        try {
            indexer.syncWithDisk(vault.id, vault.rootDir)
        } catch (e: CancellationException) {
            throw e
        } finally {
            isIndexing.value = false
        }
    }
}

private val ILLEGAL_RENAME_CHARS = Regex("""[/\\:*?"<>|\r\n\t]""")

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

internal fun buildFolderListing(
    allNotes: List<NoteEntity>,
    currentFolder: String,
): FolderListing {
    val prefix = if (currentFolder.isEmpty()) "" else "$currentFolder/"
    val childFolderCounts = LinkedHashMap<String, Int>()
    val directNotes = ArrayList<NoteEntity>()

    for (note in allNotes) {
        when {
            note.folderPath == currentFolder -> directNotes.add(note)
            prefix.isEmpty() && note.folderPath.isNotEmpty() -> {
                val topFolder = note.folderPath.substringBefore('/')
                childFolderCounts[topFolder] = (childFolderCounts[topFolder] ?: 0) + 1
            }
            prefix.isNotEmpty() && note.folderPath.startsWith(prefix) -> {
                val remainder = note.folderPath.removePrefix(prefix)
                val nextSegment = remainder.substringBefore('/')
                val fullPath = "$prefix$nextSegment"
                childFolderCounts[fullPath] = (childFolderCounts[fullPath] ?: 0) + 1
            }
        }
    }

    val folders = childFolderCounts.entries
        .map { (fullPath, count) ->
            FolderRow(
                name = fullPath.substringAfterLast('/'),
                fullPath = fullPath,
                noteCount = count,
            )
        }
        .sortedBy { it.name.lowercase() }

    directNotes.sortWith(
        compareByDescending<NoteEntity> { it.lastModified }
            .thenBy { it.title.lowercase() },
    )

    return FolderListing(folders = folders, notes = directNotes)
}
