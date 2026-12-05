package io.gitshard.gitshard.feature.conflicts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultMutation
import io.gitshard.gitshard.core.VaultMutationKind
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.sync.VaultSyncCoordinator
import io.gitshard.gitshard.data.sync.VaultSyncState
import io.gitshard.gitshard.git.ConflictChoice
import io.gitshard.gitshard.git.ConflictFile
import io.gitshard.gitshard.git.ConflictKind
import io.gitshard.gitshard.git.ConflictParser
import io.gitshard.gitshard.git.SyncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ConflictItemUi(
    val file: ConflictFile,
    val hunkChoices: Map<Int, ConflictChoice> = emptyMap(),
    val isResolving: Boolean = false,
) {
    val canApplyContent: Boolean
        get() {
            val doc = file.document ?: return false
            return doc.hunks.isNotEmpty() && doc.hunks.all { it.id in hunkChoices }
        }
}

data class ConflictsUiState(
    val vaultId: String,
    val isLoading: Boolean = true,
    val isAborting: Boolean = false,
    val items: List<ConflictItemUi> = emptyList(),
    val loadError: String? = null,
)

sealed interface ConflictsEvent {
    data class ShowMessage(val message: String) : ConflictsEvent
    data class ResolvedAll(val message: String? = null) : ConflictsEvent
    data object MergeAborted : ConflictsEvent
}

class ConflictsViewModel internal constructor(
    val vaultId: String,
    private val loadConflictFiles: suspend () -> List<ConflictFile>,
    private val resolveConflictAction: suspend (VaultPath, Boolean, String?) -> SyncResult,
    private val abortMergeAction: suspend () -> SyncResult,
    private val vaultMutations: Flow<VaultMutation>,
    private val syncStateFlow: Flow<VaultSyncState>,
    private val dispatchers: AppDispatchers = AppDispatchers(),
) : ViewModel() {

    constructor(
        vaultId: String,
        syncCoordinator: VaultSyncCoordinator,
        vaultMutations: Flow<VaultMutation>,
        dispatchers: AppDispatchers = AppDispatchers(),
    ) : this(
        vaultId = vaultId,
        loadConflictFiles = { syncCoordinator.loadConflicts(vaultId) },
        resolveConflictAction = { path, deleted, resolvedContent ->
            syncCoordinator.resolveConflict(vaultId, path, deleted, resolvedContent)
        },
        abortMergeAction = { syncCoordinator.abortMerge(vaultId) },
        vaultMutations = vaultMutations,
        syncStateFlow = syncCoordinator.observeState(vaultId),
        dispatchers = dispatchers,
    )

    private val _uiState = MutableStateFlow(ConflictsUiState(vaultId = vaultId))
    val uiState: StateFlow<ConflictsUiState> = _uiState.asStateFlow()

    private val _events = Channel<ConflictsEvent>(Channel.BUFFERED)
    val events: Flow<ConflictsEvent> = _events.receiveAsFlow()

    private val refreshMutex = Mutex()

    init {
        refresh()
        viewModelScope.launch {
            vaultMutations
                .filter { it.vaultId == vaultId && it.kind != VaultMutationKind.CONFIG }
                .conflate()
                .collect {
                    val state = _uiState.value
                    if (!state.isAborting && state.items.none { it.isResolving }) {
                        refreshInternal()
                    }
                }
        }
        viewModelScope.launch {
            syncStateFlow
                .drop(1)
                .collect { syncState ->
                    val ui = _uiState.value
                    if (syncState !is VaultSyncState.Conflicts &&
                        syncState !is VaultSyncState.Syncing &&
                        ui.items.isNotEmpty() &&
                        !ui.isAborting &&
                        ui.items.none { it.isResolving }
                    ) {
                        refreshInternal()
                    }
                }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            refreshInternal()
        }
    }

    fun selectHunkChoice(path: VaultPath, hunkId: Int, choice: ConflictChoice) {
        _uiState.update { state ->
            state.copy(
                items = state.items.map { item ->
                    if (item.file.path == path) {
                        item.copy(hunkChoices = item.hunkChoices + (hunkId to choice))
                    } else {
                        item
                    }
                },
            )
        }
    }

    fun selectAllForFile(path: VaultPath, choice: ConflictChoice) {
        _uiState.update { state ->
            state.copy(
                items = state.items.map { item ->
                    val doc = item.file.document
                    if (item.file.path == path && doc != null) {
                        item.copy(hunkChoices = doc.hunks.associate { it.id to choice })
                    } else {
                        item
                    }
                },
            )
        }
    }

    fun applyContentResolution(path: VaultPath) {
        val item = _uiState.value.items.firstOrNull { it.file.path == path } ?: return
        if (item.isResolving || _uiState.value.isAborting) return
        val doc = item.file.document ?: return
        if (!item.canApplyContent) {
            _events.trySend(ConflictsEvent.ShowMessage("Select a resolution for every conflict section"))
            return
        }

        setResolving(path, resolving = true)
        viewModelScope.launch {
            val resolvedText = try {
                withContext(dispatchers.default) {
                    ConflictParser.resolve(doc, item.hunkChoices)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setResolving(path, resolving = false)
                _events.trySend(ConflictsEvent.ShowMessage(e.message ?: "Failed to build resolved file"))
                return@launch
            }
            handleResolutionResult(
                path = path,
                result = resolveConflictAction(path, false, resolvedText),
            )
        }
    }

    fun resolveBinaryOrMissing(path: VaultPath, deleted: Boolean) {
        val item = _uiState.value.items.firstOrNull { it.file.path == path } ?: return
        if (item.isResolving || _uiState.value.isAborting) return

        setResolving(path, resolving = true)
        viewModelScope.launch {
            handleResolutionResult(
                path = path,
                result = resolveConflictAction(path, deleted, null),
            )
        }
    }

    fun abortMerge() {
        val state = _uiState.value
        if (state.isAborting || state.items.any { it.isResolving }) return
        _uiState.update { it.copy(isAborting = true) }
        viewModelScope.launch {
            when (val result = abortMergeAction()) {
                is SyncResult.Error -> {
                    _uiState.update { it.copy(isAborting = false) }
                    _events.trySend(ConflictsEvent.ShowMessage(result.message))
                }
                else -> {
                    _uiState.update { it.copy(isAborting = false, items = emptyList()) }
                    _events.trySend(ConflictsEvent.MergeAborted)
                }
            }
        }
    }

    private suspend fun handleResolutionResult(path: VaultPath, result: SyncResult) {
        when (result) {
            is SyncResult.Conflicts -> {
                refreshInternal()
            }
            SyncResult.UpToDate,
            is SyncResult.Synced,
                -> {
                _uiState.update { it.copy(items = emptyList()) }
                _events.trySend(ConflictsEvent.ResolvedAll())
            }
            is SyncResult.Error -> {
                setResolving(path, resolving = false)
                refreshInternal()
                if (_uiState.value.items.isEmpty() && _uiState.value.loadError == null) {
                    _events.trySend(
                        ConflictsEvent.ResolvedAll("Conflicts resolved. Sync failed: ${result.message}"),
                    )
                } else {
                    _events.trySend(ConflictsEvent.ShowMessage(result.message))
                }
            }
        }
    }

    private suspend fun refreshInternal() {
        refreshMutex.withLock {
            try {
                val files = loadConflictFiles()
                val previousChoices = _uiState.value.items.associate { it.file.path to it.hunkChoices }
                val nextItems = files.map { file ->
                    val preserved = if (file.kind == ConflictKind.CONTENT && file.document != null) {
                        val validIds = file.document.hunks.mapTo(HashSet()) { it.id }
                        previousChoices[file.path]?.filterKeys { it in validIds }.orEmpty()
                    } else {
                        emptyMap()
                    }
                    ConflictItemUi(file = file, hunkChoices = preserved)
                }
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        items = nextItems,
                        loadError = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadError = e.message ?: "Failed to load conflicts",
                    )
                }
            }
        }
    }

    private fun setResolving(path: VaultPath, resolving: Boolean) {
        _uiState.update { state ->
            state.copy(
                items = state.items.map { item ->
                    if (item.file.path == path) item.copy(isResolving = resolving) else item
                },
            )
        }
    }
}
