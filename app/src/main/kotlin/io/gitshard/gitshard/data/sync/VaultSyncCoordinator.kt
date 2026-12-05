package io.gitshard.gitshard.data.sync

import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.AtomicFileWriter
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.core.VaultMutationKind
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.VaultIndexer
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.CredentialsReadResult
import io.gitshard.gitshard.data.prefs.CredentialsStore
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.git.CommitResult
import io.gitshard.gitshard.git.ConflictFile
import io.gitshard.gitshard.git.ConflictParser
import io.gitshard.gitshard.git.FetchResult
import io.gitshard.gitshard.git.GitClient
import io.gitshard.gitshard.git.GitCredentials
import io.gitshard.gitshard.git.GitErrorKind
import io.gitshard.gitshard.git.GitException
import io.gitshard.gitshard.git.PullResult
import io.gitshard.gitshard.git.PushResult
import io.gitshard.gitshard.git.SyncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

enum class SyncPhase {
    COMMITTING,
    PULLING,
    INDEXING,
    PUSHING,
}

data class VaultExternalChange(
    val vaultId: String,
    val paths: Set<VaultPath>,
    val isConflict: Boolean = false,
)

sealed interface VaultSyncState {
    data object Idle : VaultSyncState

    data class Syncing(val phase: SyncPhase) : VaultSyncState

    data class Synced(
        val atEpochMillis: Long,
        val result: SyncResult,
    ) : VaultSyncState

    data class Conflicts(
        val atEpochMillis: Long,
        val paths: Set<VaultPath>,
    ) : VaultSyncState

    data class Failed(
        val atEpochMillis: Long,
        val message: String,
        val errorKind: GitErrorKind = GitErrorKind.UNKNOWN,
        val lastSyncedAtEpochMillis: Long? = null,
    ) : VaultSyncState
}

class VaultSyncCoordinator internal constructor(
    private val vaultRegistry: VaultRegistryStore,
    private val credentialsStore: CredentialsStore,
    private val appPreferences: AppPreferences,
    private val gitClient: GitClient,
    private val reindexPaths: suspend (vaultId: String, vaultRoot: File, paths: Collection<VaultPath>) -> Unit,
    private val scope: CoroutineScope,
    private val lockManager: VaultLockManager = VaultLockManager(),
    private val dispatchers: AppDispatchers = AppDispatchers(),
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    constructor(
        vaultRegistry: VaultRegistryStore,
        credentialsStore: CredentialsStore,
        appPreferences: AppPreferences,
        gitClient: GitClient,
        indexer: VaultIndexer,
        scope: CoroutineScope,
        lockManager: VaultLockManager = VaultLockManager(),
        dispatchers: AppDispatchers = AppDispatchers(),
        clock: Clock = Clock.systemDefaultZone(),
    ) : this(
        vaultRegistry = vaultRegistry,
        credentialsStore = credentialsStore,
        appPreferences = appPreferences,
        gitClient = gitClient,
        reindexPaths = { vaultId, vaultRoot, paths ->
            indexer.reindexPaths(vaultId, vaultRoot, paths)
        },
        scope = scope,
        lockManager = lockManager,
        dispatchers = dispatchers,
        clock = clock,
    )

    private val syncLocks = ConcurrentHashMap<String, Mutex>()
    private val debounceJobs = ConcurrentHashMap<String, Job>()
    private val activeSyncJobs = ConcurrentHashMap<String, Job>()
    private val _syncStates = MutableStateFlow(emptyMap<String, VaultSyncState>())
    private val _lastSyncedAt = MutableStateFlow(emptyMap<String, Long>())
    private val _externalChanges = MutableSharedFlow<VaultExternalChange>(extraBufferCapacity = 64)

    val syncStates = _syncStates.asStateFlow()
    val externalChanges: SharedFlow<VaultExternalChange> = _externalChanges.asSharedFlow()

    fun observeState(vaultId: String): Flow<VaultSyncState> =
        syncStates.map { it[vaultId] ?: VaultSyncState.Idle }.distinctUntilChanged()

    fun observeLastSyncedAt(vaultId: String): Flow<Long?> =
        _lastSyncedAt.map { it[vaultId] }.distinctUntilChanged()

    fun lastSyncedAt(vaultId: String): Long? = _lastSyncedAt.value[vaultId]

    fun scheduleDebouncedSync(vaultId: String) {
        val newJob = scope.launch(dispatchers.io, start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            val settings = appPreferences.current()
            if (!settings.autoSyncEnabled) return@launch
            delay(settings.syncDebounceMillis.milliseconds)
            if (self != null) {
                debounceJobs.remove(vaultId, self)
            }
            if (!appPreferences.current().autoSyncEnabled) return@launch
            syncInternal(vaultId = vaultId, commitMessage = null, cancelPendingDebounce = false)
        }
        newJob.invokeOnCompletion {
            debounceJobs.remove(vaultId, newJob)
        }
        debounceJobs.put(vaultId, newJob)?.cancel()
        newJob.start()
    }

    suspend fun clearVaultState(vaultId: String) {
        cancelDebouncedSync(vaultId)
        activeSyncJobs[vaultId]?.cancelAndJoin()
        withContext(dispatchers.io) {
            val syncMutex = syncLocks[vaultId]
            if (syncMutex != null) {
                syncMutex.withLock {
                    lockManager.release(vaultId)
                    syncLocks.remove(vaultId, syncMutex)
                }
            } else {
                lockManager.release(vaultId)
            }
            _lastSyncedAt.update { it - vaultId }
            _syncStates.update { it - vaultId }
        }
    }

    suspend fun sync(
        vaultId: String,
        commitMessage: String? = null,
    ): SyncResult = syncInternal(
        vaultId = vaultId,
        commitMessage = commitMessage,
        cancelPendingDebounce = true,
    )

    suspend fun loadConflicts(vaultId: String): List<ConflictFile> = withSyncLock(vaultId) {
        val vault = vaultRegistry.getVault(vaultId) ?: return@withSyncLock emptyList()
        if (!vault.rootDir.isDirectory || !gitClient.isGitRepository(vault.rootDir)) {
            updateState(vaultId, VaultSyncState.Idle)
            return@withSyncLock emptyList()
        }
        lockManager.withWorkTreeLock(vaultId) {
            val status = gitClient.status(vault.rootDir)
            val paths = status.conflictingPaths
            if (paths.isEmpty()) {
                if (_syncStates.value[vaultId] is VaultSyncState.Conflicts) {
                    updateState(vaultId, VaultSyncState.Idle)
                }
                emptyList()
            } else {
                updateState(vaultId, VaultSyncState.Conflicts(clock.millis(), paths))
                withContext(dispatchers.io) {
                    ConflictParser.loadFiles(vault.rootDir, paths)
                }
            }
        }
    }

    suspend fun resolveConflict(
        vaultId: String,
        path: VaultPath,
        deleted: Boolean,
        resolvedContent: String? = null,
    ): SyncResult = withSyncLock(vaultId) {
        cancelDebouncedSync(vaultId)
        val vault = vaultRegistry.getVault(vaultId)
            ?: return@withSyncLock SyncResult.Error("Vault '$vaultId' is not registered")

        if (!vault.rootDir.isDirectory || !gitClient.isGitRepository(vault.rootDir)) {
            val message = "Vault '${vault.name}' is not a Git repository"
            updateState(vaultId, failedState(vaultId, message, GitErrorKind.CONFIG))
            return@withSyncLock SyncResult.Error(message, isRetryable = false)
        }

        val remainingConflicts = try {
            lockManager.withWorkTreeLock(vaultId) {
                if (!deleted && resolvedContent != null) {
                    withContext(dispatchers.io) {
                        AtomicFileWriter.writeText(path.resolveIn(vault.rootDir), resolvedContent)
                    }
                }
                gitClient.markResolved(vault.rootDir, path, deleted = deleted)
                lockManager.markMutated(vaultId, VaultMutationKind.STRUCTURE)
                reindexPaths(vaultId, vault.rootDir, listOf(path))
                _externalChanges.tryEmit(
                    VaultExternalChange(
                        vaultId = vaultId,
                        paths = setOf(path),
                        isConflict = false,
                    ),
                )
                gitClient.status(vault.rootDir).conflictingPaths
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val kind = classifyError(e)
            val message = e.readableMessage()
            val remaining = runCatching {
                lockManager.withWorkTreeLock(vaultId) {
                    gitClient.status(vault.rootDir).conflictingPaths
                }
            }.getOrDefault(emptySet())
            if (remaining.isNotEmpty()) {
                updateState(vaultId, VaultSyncState.Conflicts(clock.millis(), remaining))
            } else {
                updateState(vaultId, failedState(vaultId, message, kind))
            }
            return@withSyncLock SyncResult.Error(message, e, isRetryable = kind.isRetryable)
        }

        if (remainingConflicts.isNotEmpty()) {
            updateState(vaultId, VaultSyncState.Conflicts(clock.millis(), remainingConflicts))
            return@withSyncLock SyncResult.Conflicts(remainingConflicts)
        }

        runSyncLocked(vault = vault, commitMessage = null)
    }

    suspend fun abortMerge(vaultId: String): SyncResult = withSyncLock(vaultId) {
        cancelDebouncedSync(vaultId)
        val vault = vaultRegistry.getVault(vaultId)
            ?: return@withSyncLock SyncResult.Error("Vault '$vaultId' is not registered")

        if (!vault.rootDir.isDirectory || !gitClient.isGitRepository(vault.rootDir)) {
            val message = "Vault '${vault.name}' is not a Git repository"
            updateState(vaultId, failedState(vaultId, message, GitErrorKind.CONFIG))
            return@withSyncLock SyncResult.Error(message, isRetryable = false)
        }

        try {
            lockManager.withWorkTreeLock(vaultId) {
                val statusBefore = gitClient.status(vault.rootDir)
                val affectedPaths = LinkedHashSet<VaultPath>().apply {
                    addAll(statusBefore.conflictingPaths)
                    statusBefore.changes.mapTo(this) { it.path }
                }
                gitClient.abortMerge(vault.rootDir)
                lockManager.markMutated(vaultId, VaultMutationKind.STRUCTURE)
                if (affectedPaths.isNotEmpty()) {
                    reindexPaths(vaultId, vault.rootDir, affectedPaths)
                    _externalChanges.tryEmit(
                        VaultExternalChange(
                            vaultId = vaultId,
                            paths = affectedPaths,
                            isConflict = false,
                        ),
                    )
                }
            }
            updateState(vaultId, VaultSyncState.Idle)
            SyncResult.UpToDate
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val kind = classifyError(e)
            val message = e.readableMessage()
            updateState(vaultId, failedState(vaultId, message, kind))
            SyncResult.Error(message, e, isRetryable = kind.isRetryable)
        }
    }

    suspend fun clearStaleLockAndSync(
        vaultId: String,
        commitMessage: String? = null,
    ): SyncResult {
        val lockClearError = withSyncLock(vaultId) {
            cancelDebouncedSync(vaultId)
            val vault = vaultRegistry.getVault(vaultId)
                ?: return@withSyncLock SyncResult.Error("Vault '$vaultId' is not registered")

            if (!vault.rootDir.isDirectory || !gitClient.isGitRepository(vault.rootDir)) {
                val message = "Vault '${vault.name}' is not a Git repository"
                updateState(vaultId, failedState(vaultId, message, GitErrorKind.CONFIG))
                return@withSyncLock SyncResult.Error(message, isRetryable = false)
            }

            try {
                lockManager.withWorkTreeLock(vaultId) {
                    gitClient.clearStaleLocks(vault.rootDir)
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val kind = classifyError(e)
                val message = e.readableMessage()
                updateState(vaultId, failedState(vaultId, message, kind))
                SyncResult.Error(message, e, isRetryable = kind.isRetryable)
            }
        }
        if (lockClearError != null) return lockClearError
        return sync(vaultId, commitMessage)
    }

    suspend fun updateRemoteConfig(
        vaultId: String,
        remoteUrl: String?,
        defaultBranch: String,
    ) = withSyncLock(vaultId) {
        cancelDebouncedSync(vaultId)
        val vault = vaultRegistry.getVault(vaultId)
            ?: throw IllegalStateException("Vault '$vaultId' is not registered")
        if (!vault.rootDir.isDirectory || !gitClient.isGitRepository(vault.rootDir)) {
            throw IllegalStateException("Vault '${vault.name}' is not a Git repository")
        }
        lockManager.withWorkTreeLock(vaultId) {
            gitClient.setRemoteUrl(
                repoDir = vault.rootDir,
                remoteUrl = remoteUrl,
                defaultBranch = defaultBranch,
            )
        }
    }

    suspend fun syncAll(): Map<String, SyncResult> {
        val vaults = vaultRegistry.getAllVaults()
        val results = LinkedHashMap<String, SyncResult>(vaults.size)
        for (vault in vaults) {
            withSyncLock(vault.id) {
                val current = vaultRegistry.getVault(vault.id) ?: return@withSyncLock
                if (current.rootDir.isDirectory && gitClient.isGitRepository(current.rootDir)) {
                    cancelDebouncedSync(vault.id)
                    results[vault.id] = runSyncLocked(vault = current, commitMessage = null)
                }
            }
        }
        return results
    }

    private suspend fun syncInternal(
        vaultId: String,
        commitMessage: String?,
        cancelPendingDebounce: Boolean,
    ): SyncResult = withSyncLock(vaultId) {
        if (cancelPendingDebounce) {
            cancelDebouncedSync(vaultId)
        }
        val vault = vaultRegistry.getVault(vaultId)
            ?: return@withSyncLock SyncResult.Error("Vault '$vaultId' is not registered")

        if (!vault.rootDir.isDirectory || !gitClient.isGitRepository(vault.rootDir)) {
            val message = "Vault '${vault.name}' is not a Git repository"
            updateState(vaultId, failedState(vaultId, message, GitErrorKind.CONFIG))
            return@withSyncLock SyncResult.Error(message)
        }

        runSyncLocked(vault = vault, commitMessage = commitMessage)
    }

    private suspend fun runSyncLocked(
        vault: VaultConfig,
        commitMessage: String?,
    ): SyncResult {
        val vaultId = vault.id
        val previousState = _syncStates.value[vaultId] ?: VaultSyncState.Idle
        val syncJob = currentCoroutineContext()[Job]
        if (syncJob != null) {
            activeSyncJobs[vaultId] = syncJob
        }
        var terminalStateSet = false

        fun finish(state: VaultSyncState, result: SyncResult): SyncResult {
            if (state is VaultSyncState.Synced) {
                _lastSyncedAt.update { it + (vaultId to state.atEpochMillis) }
            }
            updateState(vaultId, state)
            terminalStateSet = true
            return result
        }

        return try {
            val credentials = when (val creds = credentialsStore.read(vaultId)) {
                is CredentialsReadResult.Available -> creds.credentials
                CredentialsReadResult.Empty -> GitCredentials.None
                is CredentialsReadResult.DecryptionFailed -> {
                    val message = "Stored Git credentials could not be decrypted. Re-enter them in Settings."
                    return finish(
                        state = failedState(vaultId, message, GitErrorKind.AUTH),
                        result = SyncResult.Error(message, creds.cause, isRetryable = false),
                    )
                }
            }

            val effectiveMessage = commitMessage?.trim()?.takeIf { it.isNotEmpty() } ?: defaultCommitMessage()
            updateState(vaultId, VaultSyncState.Syncing(SyncPhase.COMMITTING))
            val (initialCommit, initialVersion) = lockManager.withWorkTreeLock(vaultId) {
                gitClient.commitAllIfDirty(vault.rootDir, effectiveMessage, vault.author) to
                    lockManager.mutationVersion(vaultId)
            }
            var committedId: String? = when (initialCommit) {
                is CommitResult.Committed -> initialCommit.commitId
                CommitResult.NothingToCommit -> null
                is CommitResult.HasConflicts -> {
                    return finish(
                        state = VaultSyncState.Conflicts(clock.millis(), initialCommit.paths),
                        result = SyncResult.Conflicts(initialCommit.paths),
                    )
                }
            }
            var syncedWorkTreeVersion = initialVersion
            val pulledPaths = LinkedHashSet<VaultPath>()
            var lastNonFastForward: PushResult.RejectedNonFastForward? = null
            repeat(MAX_PUSH_ATTEMPTS) {
                updateState(vaultId, VaultSyncState.Syncing(SyncPhase.PULLING))
                when (val fetched = gitClient.fetch(vault.rootDir, credentials)) {
                    FetchResult.NoRemote -> {
                        val result = syncedOrUpToDate(committedId, pulledPaths, pushed = false)
                        return finish(VaultSyncState.Synced(clock.millis(), result), result)
                    }

                    is FetchResult.Failed -> {
                        val kind = if (fetched.isRetryable) GitErrorKind.NETWORK else GitErrorKind.UNKNOWN
                        return finish(
                            state = failedState(vaultId, fetched.message, kind),
                            result = SyncResult.Error(fetched.message, isRetryable = fetched.isRetryable),
                        )
                    }

                    FetchResult.Fetched -> Unit
                }

                val mergeOutcome = lockManager.withWorkTreeLock(vaultId) {
                    val currentVersion = lockManager.mutationVersion(vaultId)
                    if (currentVersion != syncedWorkTreeVersion) {
                        when (val preMergeCommit = gitClient.commitAllIfDirty(vault.rootDir, effectiveMessage, vault.author)) {
                            is CommitResult.Committed -> committedId = preMergeCommit.commitId
                            CommitResult.NothingToCommit -> Unit
                            is CommitResult.HasConflicts -> {
                                return@withWorkTreeLock MergeStepOutcome.Stop(
                                    state = VaultSyncState.Conflicts(clock.millis(), preMergeCommit.paths),
                                    result = SyncResult.Conflicts(preMergeCommit.paths),
                                )
                            }
                        }
                        syncedWorkTreeVersion = currentVersion
                    }

                    when (val pull = gitClient.mergeFetched(vault.rootDir, vault.author)) {
                        PullResult.NoRemote -> {
                            val result = syncedOrUpToDate(committedId, pulledPaths, pushed = false)
                            MergeStepOutcome.Stop(VaultSyncState.Synced(clock.millis(), result), result)
                        }

                        PullResult.UpToDate -> MergeStepOutcome.Continue

                        is PullResult.Merged -> {
                            if (pull.changedPaths.isNotEmpty()) {
                                pulledPaths.addAll(pull.changedPaths)
                                updateState(vaultId, VaultSyncState.Syncing(SyncPhase.INDEXING))
                                reindexPaths(vaultId, vault.rootDir, pull.changedPaths)
                                _externalChanges.tryEmit(
                                    VaultExternalChange(
                                        vaultId = vaultId,
                                        paths = pull.changedPaths,
                                        isConflict = false,
                                    ),
                                )
                            }
                            MergeStepOutcome.Continue
                        }

                        is PullResult.Conflicts -> {
                            val affectedPaths = collectChangedPaths(vault.rootDir, pull.paths)
                            if (affectedPaths.isNotEmpty()) {
                                updateState(vaultId, VaultSyncState.Syncing(SyncPhase.INDEXING))
                                reindexPaths(vaultId, vault.rootDir, affectedPaths)
                                _externalChanges.tryEmit(
                                    VaultExternalChange(
                                        vaultId = vaultId,
                                        paths = affectedPaths,
                                        isConflict = true,
                                    ),
                                )
                            }
                            MergeStepOutcome.Stop(
                                state = VaultSyncState.Conflicts(clock.millis(), pull.paths),
                                result = SyncResult.Conflicts(pull.paths),
                            )
                        }

                        is PullResult.Failed -> {
                            val kind = if (pull.isRetryable) GitErrorKind.NETWORK else GitErrorKind.UNKNOWN
                            MergeStepOutcome.Stop(
                                state = failedState(vaultId, pull.message, kind),
                                result = SyncResult.Error(pull.message, isRetryable = pull.isRetryable),
                            )
                        }
                    }
                }

                if (mergeOutcome is MergeStepOutcome.Stop) {
                    return finish(mergeOutcome.state, mergeOutcome.result)
                }

                updateState(vaultId, VaultSyncState.Syncing(SyncPhase.PUSHING))
                when (val push = gitClient.push(vault.rootDir, credentials)) {
                    PushResult.Pushed -> {
                        val result = SyncResult.Synced(
                            commitId = committedId,
                            pulledPaths = pulledPaths,
                            pushed = true,
                        )
                        return finish(VaultSyncState.Synced(clock.millis(), result), result)
                    }

                    PushResult.UpToDate,
                    PushResult.NoRemote,
                        -> {
                        val result = syncedOrUpToDate(committedId, pulledPaths, pushed = false)
                        return finish(VaultSyncState.Synced(clock.millis(), result), result)
                    }

                    is PushResult.RejectedNonFastForward -> {
                        lastNonFastForward = push
                    }

                    is PushResult.Rejected -> {
                        return finish(
                            state = failedState(vaultId, push.message, GitErrorKind.AUTH),
                            result = SyncResult.Error(push.message, isRetryable = false),
                        )
                    }
                }
            }

            val message = lastNonFastForward?.message
                ?: "Remote contains work that you do not have locally"
            finish(
                state = failedState(vaultId, message, GitErrorKind.NETWORK),
                result = SyncResult.Error(message, isRetryable = true),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val kind = classifyError(e)
            val message = e.readableMessage()
            finish(
                state = failedState(vaultId, message, kind),
                result = SyncResult.Error(message, e, isRetryable = kind.isRetryable),
            )
        } finally {
            if (syncJob != null) {
                activeSyncJobs.remove(vaultId, syncJob)
            }
            if (!terminalStateSet && _syncStates.value[vaultId] is VaultSyncState.Syncing) {
                updateState(vaultId, previousState)
            }
        }
    }

    private fun failedState(
        vaultId: String,
        message: String,
        errorKind: GitErrorKind,
    ): VaultSyncState.Failed = VaultSyncState.Failed(
        atEpochMillis = clock.millis(),
        message = message,
        errorKind = errorKind,
        lastSyncedAtEpochMillis = _lastSyncedAt.value[vaultId],
    )

    private fun classifyError(e: Exception): GitErrorKind = when (e) {
        is GitException -> e.kind
        is IOException -> GitErrorKind.NETWORK
        else -> GitErrorKind.UNKNOWN
    }

    private sealed interface MergeStepOutcome {
        data object Continue : MergeStepOutcome
        data class Stop(val state: VaultSyncState, val result: SyncResult) : MergeStepOutcome
    }

    private fun cancelDebouncedSync(vaultId: String) {
        debounceJobs.remove(vaultId)?.cancel()
    }

    private suspend fun collectChangedPaths(repoDir: File, basePaths: Set<VaultPath>): Set<VaultPath> {
        val status = gitClient.status(repoDir)
        return LinkedHashSet<VaultPath>(basePaths.size + status.changes.size).apply {
            addAll(basePaths)
            addAll(status.conflictingPaths)
            status.changes.mapTo(this) { it.path }
        }
    }

    private fun syncedOrUpToDate(
        commitId: String?,
        pulledPaths: Set<VaultPath>,
        pushed: Boolean,
    ): SyncResult = if (commitId != null || pulledPaths.isNotEmpty() || pushed) {
        SyncResult.Synced(commitId = commitId, pulledPaths = pulledPaths, pushed = pushed)
    } else {
        SyncResult.UpToDate
    }

    private fun defaultCommitMessage(): String =
        "GitShard sync ${COMMIT_TIME_FORMAT.format(ZonedDateTime.now(clock))}"

    private fun Throwable.readableMessage(): String =
        generateSequence(this) { it.cause }.firstNotNullOfOrNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
            ?: javaClass.simpleName

    private fun updateState(vaultId: String, state: VaultSyncState) {
        _syncStates.update { it + (vaultId to state) }
    }

    private suspend fun <T> withSyncLock(vaultId: String, block: suspend () -> T): T =
        withContext(dispatchers.io) {
            val mutex = syncLocks.computeIfAbsent(vaultId) { Mutex() }
            mutex.withLock { block() }
        }

    private companion object {
        const val MAX_PUSH_ATTEMPTS = 2
        val COMMIT_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
    }
}
