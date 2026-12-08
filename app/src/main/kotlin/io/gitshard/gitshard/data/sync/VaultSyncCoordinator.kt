package io.gitshard.gitshard.data.sync

import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.AtomicFileWriter
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.core.VaultMutationKind
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.VaultIndexer
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.AppSettings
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
import io.gitshard.gitshard.git.GitStatusSnapshot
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
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
    private val backgroundScheduler: BackgroundSyncScheduler = NoOpBackgroundSyncScheduler,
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
        backgroundScheduler: BackgroundSyncScheduler = NoOpBackgroundSyncScheduler,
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
        backgroundScheduler = backgroundScheduler,
        dispatchers = dispatchers,
        clock = clock,
    )

    private val syncLocks = ConcurrentHashMap<String, Mutex>()
    private val sessionTimerJobs = ConcurrentHashMap<String, Job>()
    private val activeSyncJobs = ConcurrentHashMap<String, Job>()
    private val dirtySinceEpochMillis = ConcurrentHashMap<String, Long>()
    private val isInForeground = AtomicBoolean(false)
    private val lifecycleGeneration = AtomicLong(0L)
    private val lifecycleMutex = Mutex()
    private val _syncStates = MutableStateFlow(emptyMap<String, VaultSyncState>())
    private val _lastSyncedAt = MutableStateFlow(emptyMap<String, Long>())
    private val _dirtyVaults = MutableStateFlow(emptySet<String>())
    private val _externalChanges = MutableSharedFlow<VaultExternalChange>(extraBufferCapacity = 64)

    val syncStates = _syncStates.asStateFlow()
    val externalChanges: SharedFlow<VaultExternalChange> = _externalChanges.asSharedFlow()

    init {
        scope.launch(dispatchers.io) {
            appPreferences.settings
                .distinctUntilChangedBy { it.autoSyncEnabled to it.sessionSyncIntervalMinutes }
                .drop(1)
                .collect { settings ->
                    lifecycleMutex.withLock {
                        if (!settings.autoSyncEnabled) {
                            cancelAllForegroundTimers()
                            backgroundScheduler.cancelSessionSync()
                        } else if (settings.sessionSyncIntervalMinutes <= AppSettings.SESSION_SYNC_DISABLED) {
                            cancelAllForegroundTimers()
                        } else if (isInForeground.get()) {
                            for (vaultId in dirtySinceEpochMillis.keys) {
                                armForegroundTimerLocked(vaultId, settings, replaceExisting = true)
                            }
                        }
                    }
                }
        }
    }

    fun observeState(vaultId: String): Flow<VaultSyncState> =
        syncStates.map { it[vaultId] ?: VaultSyncState.Idle }.distinctUntilChanged()

    fun observeLastSyncedAt(vaultId: String): Flow<Long?> =
        _lastSyncedAt.map { it[vaultId] }.distinctUntilChanged()

    fun observeHasPendingChanges(vaultId: String): Flow<Boolean> =
        _dirtyVaults.map { vaultId in it }.distinctUntilChanged()

    fun lastSyncedAt(vaultId: String): Long? = _lastSyncedAt.value[vaultId]

    fun isAppInForeground(): Boolean = isInForeground.get()

    fun markVaultDirty(vaultId: String) {
        dirtySinceEpochMillis.putIfAbsent(vaultId, clock.millis())
        _dirtyVaults.update { it + vaultId }
        scope.launch(dispatchers.io) {
            lifecycleMutex.withLock {
                val settings = appPreferences.current()
                if (!settings.autoSyncEnabled) return@withLock
                if (isInForeground.get()) {
                    armForegroundTimerLocked(vaultId, settings)
                } else if (activeSyncJobs.isEmpty()) {
                    enqueueBackgroundSyncForDirtyVaultsLocked(settings)
                }
            }
        }
    }

    fun onAppForeground() {
        isInForeground.set(true)
        val gen = lifecycleGeneration.incrementAndGet()
        scope.launch(dispatchers.io) {
            lifecycleMutex.withLock {
                if (lifecycleGeneration.get() != gen) return@withLock
                backgroundScheduler.cancelSessionSync()
                val settings = appPreferences.current()
                if (!settings.autoSyncEnabled || settings.sessionSyncIntervalMinutes <= AppSettings.SESSION_SYNC_DISABLED) {
                    return@withLock
                }
                for (vaultId in dirtySinceEpochMillis.keys) {
                    armForegroundTimerLocked(vaultId, settings)
                }
            }
        }
    }

    fun onAppBackground() {
        isInForeground.set(false)
        val gen = lifecycleGeneration.incrementAndGet()
        cancelAllForegroundTimers()
        scope.launch(dispatchers.io) {
            lifecycleMutex.withLock {
                if (lifecycleGeneration.get() != gen) return@withLock
                enqueueBackgroundSyncForDirtyVaultsLocked()
            }
        }
    }

    suspend fun clearVaultState(vaultId: String) {
        clearDirty(vaultId)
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
            lifecycleMutex.withLock {
                if (dirtySinceEpochMillis.isEmpty() && !isInForeground.get()) {
                    backgroundScheduler.cancelSessionSync()
                }
            }
        }
    }

    suspend fun sync(
        vaultId: String,
        commitMessage: String? = null,
    ): SyncResult = syncInternal(
        vaultId = vaultId,
        commitMessage = commitMessage,
        cancelPendingTimer = true,
    )

    suspend fun refreshRepoStatus(vaultId: String): GitStatusSnapshot? = withSyncLock(vaultId) {
        val vault = vaultRegistry.getVault(vaultId) ?: return@withSyncLock null
        if (!vault.rootDir.isDirectory || !gitClient.isGitRepository(vault.rootDir)) {
            return@withSyncLock null
        }
        val (status, observedVersion) = try {
            lockManager.withWorkTreeLock(vaultId) {
                val version = lockManager.mutationVersion(vaultId)
                gitClient.status(vault.rootDir) to version
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withSyncLock null
        }

        val currentState = _syncStates.value[vaultId]
        when {
            status.hasConflicts -> {
                cancelForegroundTimer(vaultId)
                if (currentState !is VaultSyncState.Conflicts || currentState.paths != status.conflictingPaths) {
                    updateState(vaultId, VaultSyncState.Conflicts(clock.millis(), status.conflictingPaths))
                }
            }

            status.hasPendingSync -> {
                if (currentState is VaultSyncState.Conflicts) {
                    updateState(vaultId, VaultSyncState.Idle)
                }
                dirtySinceEpochMillis.putIfAbsent(vaultId, clock.millis())
                _dirtyVaults.update { it + vaultId }
                val isPermanentFailure = (currentState as? VaultSyncState.Failed)?.errorKind?.isRetryable == false
                if (!isPermanentFailure) {
                    lifecycleMutex.withLock {
                        if (isInForeground.get()) {
                            armForegroundTimerLocked(vaultId, appPreferences.current())
                        }
                    }
                }
            }

            else -> {
                if (currentState is VaultSyncState.Conflicts) {
                    updateState(vaultId, VaultSyncState.Idle)
                }
                if (lockManager.mutationVersion(vaultId) == observedVersion) {
                    clearDirty(vaultId)
                }
            }
        }
        status
    }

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
        cancelForegroundTimer(vaultId)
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
        cancelForegroundTimer(vaultId)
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
            clearDirty(vaultId)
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
            cancelForegroundTimer(vaultId)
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
        cancelForegroundTimer(vaultId)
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

    suspend fun syncVaults(vaultIds: Collection<String>): Map<String, SyncResult> {
        val distinctIds = vaultIds.distinct()
        val results = LinkedHashMap<String, SyncResult>(distinctIds.size)
        for (vaultId in distinctIds) {
            withSyncLock(vaultId) {
                val current = vaultRegistry.getVault(vaultId) ?: return@withSyncLock
                if (current.rootDir.isDirectory && gitClient.isGitRepository(current.rootDir)) {
                    cancelForegroundTimer(vaultId)
                    results[vaultId] = runSyncLocked(vault = current, commitMessage = null)
                }
            }
        }
        return results
    }

    suspend fun syncAll(): Map<String, SyncResult> =
        syncVaults(vaultRegistry.getAllVaults().map { it.id })

    private suspend fun syncInternal(
        vaultId: String,
        commitMessage: String?,
        cancelPendingTimer: Boolean,
    ): SyncResult = withSyncLock(vaultId) {
        if (cancelPendingTimer) {
            cancelForegroundTimer(vaultId)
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
        var syncedWorkTreeVersion: Long? = null

        fun finish(state: VaultSyncState, result: SyncResult): SyncResult {
            if (state is VaultSyncState.Synced) {
                _lastSyncedAt.update { it + (vaultId to state.atEpochMillis) }
            }
            updateState(vaultId, state)
            handlePostSyncDirtyState(vaultId, result, syncedWorkTreeVersion)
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

            val explicitMessage = commitMessage?.trim()?.takeIf { it.isNotEmpty() }
            updateState(vaultId, VaultSyncState.Syncing(SyncPhase.COMMITTING))
            val (initialCommit, initialVersion) = lockManager.withWorkTreeLock(vaultId) {
                gitClient.commitAllIfDirty(vault.rootDir, explicitMessage, vault.author) to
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
            syncedWorkTreeVersion = initialVersion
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
                        when (val preMergeCommit = gitClient.commitAllIfDirty(vault.rootDir, explicitMessage, vault.author)) {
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

    private fun handlePostSyncDirtyState(
        vaultId: String,
        result: SyncResult,
        syncedWorkTreeVersion: Long?,
    ) {
        when (result) {
            SyncResult.UpToDate,
            is SyncResult.Synced,
                -> {
                val latestVersion = lockManager.mutationVersion(vaultId)
                if (syncedWorkTreeVersion != null && latestVersion == syncedWorkTreeVersion) {
                    clearDirty(vaultId)
                } else if (dirtySinceEpochMillis.containsKey(vaultId)) {
                    dirtySinceEpochMillis[vaultId] = clock.millis()
                    rearmAfterSync(vaultId, scheduleBackground = true)
                }
            }

            is SyncResult.Error -> {
                if (result.isRetryable && dirtySinceEpochMillis.containsKey(vaultId)) {
                    dirtySinceEpochMillis[vaultId] = clock.millis()
                    rearmAfterSync(vaultId, scheduleBackground = false)
                }
            }

            is SyncResult.Conflicts -> {
                cancelForegroundTimer(vaultId)
            }
        }
    }

    private fun rearmAfterSync(
        vaultId: String,
        scheduleBackground: Boolean,
    ) {
        if (!isInForeground.get() && !scheduleBackground) return
        scope.launch(dispatchers.io) {
            lifecycleMutex.withLock {
                val settings = appPreferences.current()
                if (isInForeground.get()) {
                    armForegroundTimerLocked(vaultId, settings, replaceExisting = true)
                } else if (scheduleBackground) {
                    enqueueBackgroundSyncForDirtyVaultsLocked(settings)
                }
            }
        }
    }

    private fun armForegroundTimerLocked(
        vaultId: String,
        settings: AppSettings,
        replaceExisting: Boolean = false,
    ) {
        if (!isInForeground.get() ||
            !settings.autoSyncEnabled ||
            settings.sessionSyncIntervalMinutes <= AppSettings.SESSION_SYNC_DISABLED
        ) {
            cancelForegroundTimer(vaultId)
            return
        }
        val dirtySince = dirtySinceEpochMillis[vaultId] ?: return
        if (!replaceExisting && sessionTimerJobs[vaultId]?.isActive == true) {
            return
        }

        val intervalMillis = settings.sessionSyncIntervalMinutes * 60_000L
        val elapsedMillis = (clock.millis() - dirtySince).coerceAtLeast(0L)
        val delayMillis = (intervalMillis - elapsedMillis).coerceAtLeast(0L)

        val newJob = scope.launch(dispatchers.io, start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            if (delayMillis > 0L) {
                delay(delayMillis.milliseconds)
            }
            if (self != null) {
                sessionTimerJobs.remove(vaultId, self)
            }
            val latest = appPreferences.current()
            if (!isInForeground.get() ||
                !latest.autoSyncEnabled ||
                latest.sessionSyncIntervalMinutes <= AppSettings.SESSION_SYNC_DISABLED ||
                !dirtySinceEpochMillis.containsKey(vaultId)
            ) {
                return@launch
            }
            syncInternal(vaultId = vaultId, commitMessage = null, cancelPendingTimer = false)
        }
        newJob.invokeOnCompletion {
            sessionTimerJobs.remove(vaultId, newJob)
        }
        sessionTimerJobs.put(vaultId, newJob)?.cancel()
        newJob.start()
    }

    private suspend fun enqueueBackgroundSyncForDirtyVaultsLocked(
        settings: AppSettings? = null,
    ) {
        val effectiveSettings = settings ?: appPreferences.current()
        if (!effectiveSettings.autoSyncEnabled) return
        val dirtyIds = dirtySinceEpochMillis.keys.toList()
        if (dirtyIds.isEmpty()) return

        val vaults = vaultRegistry.getAllVaults().associateBy { it.id }
        val validIds = ArrayList<String>(dirtyIds.size)
        var requiresNetwork = false
        for (id in dirtyIds) {
            val vault = vaults[id] ?: continue
            if (!vault.rootDir.isDirectory || !gitClient.isGitRepository(vault.rootDir)) continue
            validIds.add(id)
            if (!vault.remoteUrl.isNullOrBlank()) {
                requiresNetwork = true
            }
        }
        if (validIds.isEmpty() || isInForeground.get()) return

        backgroundScheduler.enqueueSessionSync(
            vaultIds = validIds,
            delaySeconds = BACKGROUND_SYNC_DELAY_SECONDS,
            syncOnMeteredNetwork = effectiveSettings.syncOnMeteredNetwork,
            requiresNetwork = requiresNetwork,
        )
    }

    private fun clearDirty(vaultId: String) {
        dirtySinceEpochMillis.remove(vaultId)
        _dirtyVaults.update { it - vaultId }
        cancelForegroundTimer(vaultId)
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

    private fun cancelForegroundTimer(vaultId: String) {
        sessionTimerJobs.remove(vaultId)?.cancel()
    }

    private fun cancelAllForegroundTimers() {
        for (vaultId in sessionTimerJobs.keys.toList()) {
            sessionTimerJobs.remove(vaultId)?.cancel()
        }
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

    companion object {
        private const val MAX_PUSH_ATTEMPTS = 2
        internal const val BACKGROUND_SYNC_DELAY_SECONDS = 20L
    }
}
