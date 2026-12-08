package io.gitshard.gitshard.git.jgit

import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.git.CommitMessageGenerator
import io.gitshard.gitshard.git.CommitResult
import io.gitshard.gitshard.git.ConflictParser
import io.gitshard.gitshard.git.FetchResult
import io.gitshard.gitshard.git.FileChange
import io.gitshard.gitshard.git.FileChangeKind
import io.gitshard.gitshard.git.GitAuthor
import io.gitshard.gitshard.git.GitClient
import io.gitshard.gitshard.git.GitCommit
import io.gitshard.gitshard.git.GitCredentials
import io.gitshard.gitshard.git.GitException
import io.gitshard.gitshard.git.GitRepoState
import io.gitshard.gitshard.git.GitStatusSnapshot
import io.gitshard.gitshard.git.PullResult
import io.gitshard.gitshard.git.PushResult
import io.gitshard.gitshard.git.jgit.JGitAuth.applyTransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.CheckoutCommand
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.MergeCommand
import org.eclipse.jgit.api.MergeResult
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.api.errors.CanceledException
import org.eclipse.jgit.api.errors.CheckoutConflictException
import org.eclipse.jgit.api.errors.InvalidConfigurationException
import org.eclipse.jgit.api.errors.RefNotAdvertisedException
import org.eclipse.jgit.diff.DiffEntry
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.dircache.DirCacheCheckout
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.errors.CheckoutConflictException as CoreCheckoutConflictException
import org.eclipse.jgit.lib.BranchConfig
import org.eclipse.jgit.lib.BranchTrackingStatus
import org.eclipse.jgit.lib.ConfigConstants
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.RepositoryCache
import org.eclipse.jgit.lib.RepositoryState
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteConfig
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.treewalk.AbstractTreeIterator
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.EmptyTreeIterator
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.io.DisabledOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

class JGitClient internal constructor(
    private val dispatchers: AppDispatchers,
    private val progressMonitorFactory: (CoroutineContext) -> ProgressMonitor,
) : GitClient {

    constructor(dispatchers: AppDispatchers = AppDispatchers()) : this(
        dispatchers = dispatchers,
        progressMonitorFactory = JGitAuth::progressMonitor,
    )

    private val repoLocks = ConcurrentHashMap<String, Mutex>()

    init {
        JGitConfig.installGlobalDefaults()
    }

    override suspend fun init(repoDir: File, defaultBranch: String) =
        withRepoLock(repoDir) {
            repoDir.mkdirs()
            Git.init()
                .setDirectory(repoDir)
                .setInitialBranch(defaultBranch)
                .call()
                .use { git ->
                    JGitConfig.applyRepoDefaults(git.repository)
                }
        }

    override suspend fun clone(
        remoteUrl: String,
        targetDir: File,
        credentials: GitCredentials,
        branch: String?,
    ) = withRepoLockMonitor(targetDir) { monitor ->
        val cmd = Git.cloneRepository()
            .setURI(remoteUrl)
            .setDirectory(targetDir)
            .setProgressMonitor(monitor)
            .applyTransportConfig(credentials)
        if (!branch.isNullOrBlank()) {
            cmd.setBranch(branch)
        }
        cmd.call().use { git ->
            val repo = git.repository
            if (repo.resolve(Constants.HEAD) == null) {
                val targetBranch = branch?.takeIf { it.isNotBlank() } ?: DEFAULT_BRANCH
                val fullBranchRef = Constants.R_HEADS + targetBranch
                if (repo.fullBranch != fullBranchRef) {
                    repo.updateRef(Constants.HEAD).link(fullBranchRef)
                }
                repo.config.apply {
                    setString(
                        ConfigConstants.CONFIG_BRANCH_SECTION,
                        targetBranch,
                        ConfigConstants.CONFIG_KEY_REMOTE,
                        Constants.DEFAULT_REMOTE_NAME,
                    )
                    setString(
                        ConfigConstants.CONFIG_BRANCH_SECTION,
                        targetBranch,
                        ConfigConstants.CONFIG_KEY_MERGE,
                        fullBranchRef,
                    )
                    save()
                }
            }
            JGitConfig.applyRepoDefaults(repo)
        }
    }

    override suspend fun isGitRepository(dir: File): Boolean =
        withContext(dispatchers.io) {
            val gitDir = File(dir, Constants.DOT_GIT)
            gitDir.exists() && RepositoryCache.FileKey.isGitRepository(gitDir, FS.DETECTED)
        }

    override suspend fun status(repoDir: File): GitStatusSnapshot =
        withRepoLock(repoDir) {
            openGit(repoDir).use { git ->
                val repo = git.repository
                val status = git.status().call()
                val changes = ArrayList<FileChange>()
                val conflicting = LinkedHashSet<VaultPath>()

                status.conflicting.forEach { raw ->
                    VaultPath.ofOrNull(raw)?.let { path ->
                        conflicting.add(path)
                        changes.add(FileChange(path, FileChangeKind.CONFLICTING, isStaged = false))
                    }
                }
                status.added.forEach { raw ->
                    VaultPath.ofOrNull(raw)?.takeIf { it !in conflicting }?.let {
                        changes.add(FileChange(it, FileChangeKind.ADDED, isStaged = true))
                    }
                }
                status.changed.forEach { raw ->
                    VaultPath.ofOrNull(raw)?.takeIf { it !in conflicting }?.let {
                        changes.add(FileChange(it, FileChangeKind.MODIFIED, isStaged = true))
                    }
                }
                status.removed.forEach { raw ->
                    VaultPath.ofOrNull(raw)?.takeIf { it !in conflicting }?.let {
                        changes.add(FileChange(it, FileChangeKind.DELETED, isStaged = true))
                    }
                }
                status.modified.forEach { raw ->
                    VaultPath.ofOrNull(raw)?.takeIf { it !in conflicting }?.let {
                        changes.add(FileChange(it, FileChangeKind.MODIFIED, isStaged = false))
                    }
                }
                status.missing.forEach { raw ->
                    VaultPath.ofOrNull(raw)?.takeIf { it !in conflicting }?.let {
                        changes.add(FileChange(it, FileChangeKind.DELETED, isStaged = false))
                    }
                }
                status.untracked.forEach { raw ->
                    VaultPath.ofOrNull(raw)?.takeIf { it !in conflicting }?.let {
                        changes.add(FileChange(it, FileChangeKind.UNTRACKED, isStaged = false))
                    }
                }

                GitStatusSnapshot(
                    branch = repo.branch,
                    repoState = repo.repositoryState.toGitRepoState(),
                    changes = changes.sortedBy { it.path },
                    conflictingPaths = conflicting,
                    aheadCount = computeAheadCount(git, repo),
                )
            }
        }

    override suspend fun commitAllIfDirty(
        repoDir: File,
        message: String?,
        author: GitAuthor,
    ): CommitResult = withRepoLock(repoDir) {
        openGit(repoDir).use { git ->
            JGitConfig.ensureInternalExcludes(git.repository)
            var currentStatus = git.status().call()
            val resolvedRawPaths = ArrayList<String>()

            if (currentStatus.conflicting.isNotEmpty()) {
                val twoSidedPaths = twoSidedConflictPaths(git.repository)
                val unresolvedPaths = LinkedHashSet<VaultPath>()
                for (raw in currentStatus.conflicting) {
                    val path = VaultPath.ofOrNull(raw)
                    val canAutoStage = path != null &&
                        raw in twoSidedPaths &&
                        ConflictParser.isCleanTextFile(repoDir, path)
                    if (canAutoStage) {
                        resolvedRawPaths.add(raw)
                    } else if (path != null) {
                        unresolvedPaths.add(path)
                    }
                }

                if (resolvedRawPaths.isNotEmpty()) {
                    val addCmd = git.add()
                    resolvedRawPaths.forEach { addCmd.addFilepattern(it) }
                    addCmd.call()
                    currentStatus = git.status().call()
                }

                if (currentStatus.conflicting.isNotEmpty()) {
                    val remaining = currentStatus.conflicting
                        .mapNotNullTo(LinkedHashSet(), VaultPath::ofOrNull)
                    remaining.addAll(unresolvedPaths)
                    return@withRepoLock CommitResult.HasConflicts(remaining)
                }
            }

            val isMergeCompletion = git.repository.repositoryState == RepositoryState.MERGING_RESOLVED
            val changedCount = LinkedHashSet<String>().apply {
                addAll(currentStatus.added)
                addAll(currentStatus.changed)
                addAll(currentStatus.removed)
                addAll(currentStatus.modified)
                addAll(currentStatus.missing)
                addAll(currentStatus.untracked)
                addAll(resolvedRawPaths)
            }.size
            if (!isMergeCompletion && changedCount == 0) {
                return@withRepoLock CommitResult.NothingToCommit
            }

            val effectiveMessage = message?.trim()?.takeIf { it.isNotEmpty() }
                ?: CommitMessageGenerator.generate(
                    added = currentStatus.added + currentStatus.untracked,
                    modified = currentStatus.changed + currentStatus.modified + resolvedRawPaths,
                    deleted = currentStatus.removed + currentStatus.missing,
                    isMergeCompletion = isMergeCompletion,
                )

            if (currentStatus.untracked.isNotEmpty() || currentStatus.modified.isNotEmpty()) {
                git.add().addFilepattern(".").call()
            }
            if (currentStatus.missing.isNotEmpty()) {
                git.add().setUpdate(true).addFilepattern(".").call()
            }

            val ident = PersonIdent(author.name, author.email)
            val commit = git.commit()
                .setMessage(effectiveMessage)
                .setAuthor(ident)
                .setCommitter(ident)
                .setSign(false)
                .call()

            CommitResult.Committed(
                commitId = commit.id.name,
                changedCount = changedCount,
            )
        }
    }

    override suspend fun fetch(
        repoDir: File,
        credentials: GitCredentials,
    ): FetchResult = withRepoLockMonitor(repoDir) { monitor ->
        openGit(repoDir).use { git ->
            fetchLocked(git, credentials, monitor)
        }
    }

    override suspend fun mergeFetched(
        repoDir: File,
        author: GitAuthor,
    ): PullResult = withRepoLock(repoDir) {
        openGit(repoDir).use { git ->
            mergeFetchedLocked(git, author)
        }
    }

    override suspend fun pull(
        repoDir: File,
        credentials: GitCredentials,
        author: GitAuthor,
    ): PullResult = withRepoLockMonitor(repoDir) { monitor ->
        openGit(repoDir).use { git ->
            checkRepoMergeState(git)?.let { return@withRepoLockMonitor it }
            when (val fetched = fetchLocked(git, credentials, monitor)) {
                FetchResult.NoRemote -> PullResult.NoRemote
                is FetchResult.Failed -> PullResult.Failed(
                    message = fetched.message,
                    isRetryable = fetched.isRetryable,
                )
                FetchResult.Fetched -> mergeFetchedLocked(git, author)
            }
        }
    }

    override suspend fun push(
        repoDir: File,
        credentials: GitCredentials,
    ): PushResult = withRepoLockMonitor(repoDir) { monitor ->
        openGit(repoDir).use { git ->
            val repo = git.repository
            val fullBranch = repo.fullBranch?.takeIf { it.startsWith(Constants.R_HEADS) }
            val branchName = fullBranch?.let(Repository::shortenRefName)
            val remoteName = resolveRemoteName(git, branchName)
                ?: return@withRepoLockMonitor PushResult.NoRemote
            if (repo.resolve(Constants.HEAD) == null) {
                return@withRepoLockMonitor PushResult.UpToDate
            }

            val pushCmd = git.push()
                .setRemote(remoteName)
                .setProgressMonitor(monitor)
                .applyTransportConfig(credentials)

            if (fullBranch != null && branchName != null) {
                val branchConfig = BranchConfig(repo.config, branchName)
                val remoteBranchRef = branchConfig.merge?.takeIf { it.startsWith(Constants.R_HEADS) }
                val targetRef = remoteBranchRef ?: fullBranch
                if (branchConfig.remote.isNullOrBlank() || targetRef != fullBranch) {
                    pushCmd.setRefSpecs(RefSpec("$fullBranch:$targetRef"))
                }
            }

            val results = pushCmd.call()

            val updates = results.flatMap { it.remoteUpdates }
            if (updates.isEmpty()) return@withRepoLockMonitor PushResult.UpToDate

            var anyPushed = false
            for (update in updates) {
                when (update.status) {
                    RemoteRefUpdate.Status.OK -> anyPushed = true
                    RemoteRefUpdate.Status.UP_TO_DATE -> Unit
                    RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD -> {
                        return@withRepoLockMonitor PushResult.RejectedNonFastForward(
                            update.message ?: "Remote contains work that you do not have locally",
                        )
                    }
                    else -> {
                        return@withRepoLockMonitor PushResult.Rejected(
                            update.message ?: "Push rejected (${update.status})",
                        )
                    }
                }
            }

            if (anyPushed) PushResult.Pushed else PushResult.UpToDate
        }
    }

    override suspend fun diffPaths(
        repoDir: File,
        fromCommit: String?,
        toCommit: String,
    ): Set<VaultPath> = withRepoLock(repoDir) {
        openGit(repoDir).use { git ->
            val repo = git.repository
            val fromId = fromCommit?.let(repo::resolve)
            val toId = repo.resolve(toCommit) ?: return@withRepoLock emptySet()
            diffPathsInternal(repo, fromId, toId)
        }
    }

    override suspend fun log(
        repoDir: File,
        limit: Int,
    ): List<GitCommit> = withRepoLock(repoDir) {
        openGit(repoDir).use { git ->
            if (git.repository.resolve(Constants.HEAD) == null) {
                return@withRepoLock emptyList()
            }
            git.log()
                .setMaxCount(limit.coerceAtLeast(1))
                .call()
                .map { commit ->
                    GitCommit(
                        id = commit.id.name,
                        shortId = commit.id.abbreviate(7).name(),
                        shortMessage = commit.shortMessage,
                        fullMessage = commit.fullMessage,
                        authorName = commit.authorIdent?.name.orEmpty(),
                        authorEmail = commit.authorIdent?.emailAddress.orEmpty(),
                        timestampEpochSeconds = commit.commitTime.toLong(),
                    )
                }
        }
    }

    override suspend fun markResolved(
        repoDir: File,
        path: VaultPath,
        deleted: Boolean,
    ) = withRepoLock(repoDir) {
        openGit(repoDir).use { git ->
            if (deleted) {
                git.rm().addFilepattern(path.value).call()
            } else {
                val target = path.resolveIn(repoDir)
                if (!target.exists()) {
                    runCatching {
                        git.checkout()
                            .setStage(CheckoutCommand.Stage.OURS)
                            .addPath(path.value)
                            .call()
                    }
                }
                require(target.exists() && target.isFile) {
                    "Local file does not exist for conflict resolution: ${path.value}"
                }
                git.add().addFilepattern(path.value).call()
            }
            Unit
        }
    }

    override suspend fun abortMerge(repoDir: File) = withRepoLock(repoDir) {
        openGit(repoDir).use { git ->
            val repo = git.repository
            if (repo.resolve(Constants.HEAD) != null) {
                git.reset()
                    .setMode(ResetCommand.ResetType.HARD)
                    .setRef(Constants.HEAD)
                    .call()
            }
            if (repo.repositoryState != RepositoryState.SAFE) {
                repo.writeMergeHeads(null)
                repo.writeMergeCommitMsg(null)
            }
        }
    }

    override suspend fun setRemoteUrl(
        repoDir: File,
        remoteUrl: String?,
        defaultBranch: String,
    ) = withRepoLock(repoDir) {
        openGit(repoDir).use { git ->
            val repo = git.repository
            val fullBranch = repo.fullBranch?.takeIf { it.startsWith(Constants.R_HEADS) }
            val activeBranch = fullBranch?.let(Repository::shortenRefName)
            val remoteName = resolveRemoteName(git, activeBranch) ?: Constants.DEFAULT_REMOTE_NAME
            val trimmedUrl = remoteUrl?.trim()?.takeIf { it.isNotEmpty() }
            val normalizedBranch = defaultBranch.trim().ifEmpty { DEFAULT_BRANCH }

            if (trimmedUrl == null) {
                repo.config.apply {
                    unsetSection(ConfigConstants.CONFIG_REMOTE_SECTION, remoteName)
                    activeBranch?.let { branch ->
                        unset(ConfigConstants.CONFIG_BRANCH_SECTION, branch, ConfigConstants.CONFIG_KEY_REMOTE)
                        unset(ConfigConstants.CONFIG_BRANCH_SECTION, branch, ConfigConstants.CONFIG_KEY_MERGE)
                    }
                    save()
                }
                return@withRepoLock
            }

            val existingRemotes = git.remoteList().call().map { it.name }
            if (remoteName in existingRemotes) {
                git.remoteSetUrl()
                    .setRemoteName(remoteName)
                    .setRemoteUri(URIish(trimmedUrl))
                    .call()
            } else {
                git.remoteAdd()
                    .setName(remoteName)
                    .setUri(URIish(trimmedUrl))
                    .call()
            }

            val config = repo.config
            val remoteConfig = RemoteConfig(config, remoteName)
            if (remoteConfig.fetchRefSpecs.isEmpty()) {
                remoteConfig.addFetchRefSpec(
                    RefSpec("+${Constants.R_HEADS}*:${Constants.R_REMOTES}$remoteName/*"),
                )
                remoteConfig.update(config)
            }

            val trackingBranch = activeBranch ?: normalizedBranch
            config.setString(
                ConfigConstants.CONFIG_BRANCH_SECTION,
                trackingBranch,
                ConfigConstants.CONFIG_KEY_REMOTE,
                remoteName,
            )
            config.setString(
                ConfigConstants.CONFIG_BRANCH_SECTION,
                trackingBranch,
                ConfigConstants.CONFIG_KEY_MERGE,
                "${Constants.R_HEADS}$normalizedBranch",
            )
            config.save()
        }
    }

    override suspend fun clearStaleLocks(repoDir: File): Boolean = withRepoLock(repoDir) {
        val gitDir = RepositoryCache.FileKey.resolve(repoDir, FS.DETECTED)
            ?: File(repoDir, Constants.DOT_GIT)
        if (!gitDir.isDirectory) return@withRepoLock false

        var removedAny = false
        listOf("index.lock", "HEAD.lock", "MERGE_HEAD.lock", "packed-refs.lock").forEach { name ->
            val lockFile = File(gitDir, name)
            if (lockFile.isFile && lockFile.delete()) {
                removedAny = true
            }
        }
        val refsDir = File(gitDir, "refs")
        if (refsDir.isDirectory) {
            refsDir.walkBottomUp().forEach { candidate ->
                if (candidate.isFile && candidate.name.endsWith(".lock") && candidate.delete()) {
                    removedAny = true
                }
            }
        }
        removedAny
    }

    override suspend fun releaseLock(repoDir: File) {
        val lockKey = withContext(dispatchers.io) { repoDir.canonicalPath }
        val mutex = repoLocks[lockKey] ?: return
        mutex.withLock {
            repoLocks.remove(lockKey, mutex)
        }
    }

    private suspend fun <T> withRepoLock(repoDir: File, block: () -> T): T =
        withRepoLockMonitor(repoDir) { block() }

    private suspend fun <T> withRepoLockMonitor(
        repoDir: File,
        block: (ProgressMonitor) -> T,
    ): T =
        withContext(dispatchers.io) {
            val lockKey = repoDir.canonicalPath
            val mutex = repoLocks.computeIfAbsent(lockKey) { Mutex() }
            mutex.withLock {
                coroutineContext.ensureActive()
                val monitor = progressMonitorFactory(coroutineContext)
                try {
                    block(monitor)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GitException) {
                    coroutineContext.ensureActive()
                    throw e
                } catch (e: Exception) {
                    coroutineContext.ensureActive()
                    if (generateSequence<Throwable>(e) { it.cause }.any { it is CanceledException }) {
                        throw CancellationException("Git operation cancelled", e)
                    }
                    throw JGitErrorMapper.toGitException(e)
                }
            }
        }

    private fun openGit(repoDir: File): Git = Git.open(repoDir)

    private fun twoSidedConflictPaths(repo: Repository): Set<String> {
        val stagesByPath = HashMap<String, Int>()
        val dirCache = repo.readDirCache()
        for (i in 0 until dirCache.entryCount) {
            val entry = dirCache.getEntry(i)
            val stage = entry.stage
            if (stage > 0) {
                stagesByPath[entry.pathString] = (stagesByPath[entry.pathString] ?: 0) or (1 shl stage)
            }
        }
        val bothSidesMask = (1 shl DirCacheEntry.STAGE_2) or (1 shl DirCacheEntry.STAGE_3)
        return stagesByPath.filterValues { (it and bothSidesMask) == bothSidesMask }.keys
    }

    private fun fetchLocked(
        git: Git,
        credentials: GitCredentials,
        monitor: ProgressMonitor,
    ): FetchResult {
        val repo = git.repository
        val fullBranch = repo.fullBranch
            ?: return FetchResult.Failed("Repository has no HEAD")
        if (!fullBranch.startsWith(Constants.R_HEADS)) {
            return FetchResult.Failed("Cannot pull on detached HEAD")
        }

        val branchName = Repository.shortenRefName(fullBranch)
        val remoteName = resolveRemoteName(git, branchName)
            ?: return FetchResult.NoRemote

        return try {
            git.fetch()
                .setRemote(remoteName)
                .setProgressMonitor(monitor)
                .applyTransportConfig(credentials)
                .call()
            FetchResult.Fetched
        } catch (_: RefNotAdvertisedException) {
            FetchResult.Fetched
        } catch (_: InvalidConfigurationException) {
            FetchResult.NoRemote
        }
    }

    private fun mergeFetchedLocked(
        git: Git,
        author: GitAuthor,
    ): PullResult {
        checkRepoMergeState(git)?.let { return it }
        val repo = git.repository

        val fullBranch = repo.fullBranch
            ?: return PullResult.Failed("Repository has no HEAD")
        if (!fullBranch.startsWith(Constants.R_HEADS)) {
            return PullResult.Failed("Cannot pull on detached HEAD")
        }

        val branchName = Repository.shortenRefName(fullBranch)
        val branchConfig = BranchConfig(repo.config, branchName)
        val remoteName = resolveRemoteName(git, branchName)
            ?: return PullResult.NoRemote

        val trackingRefName = branchConfig.trackingBranch?.takeIf { it.isNotBlank() }
            ?: "${Constants.R_REMOTES}$remoteName/$branchName"
        val trackingRef = repo.exactRef(trackingRefName)
            ?: return PullResult.UpToDate

        val oldHeadId = repo.resolve(Constants.HEAD) ?: return fastForwardUnbornBranch(
            repo = repo,
            fullBranch = fullBranch,
            targetId = trackingRef.objectId ?: return PullResult.UpToDate,
        )

        val mergeResult = try {
            git.merge()
                .include(trackingRef)
                .setFastForward(MergeCommand.FastForwardMode.FF)
                .setCommit(false)
                .call()
        } catch (e: CheckoutConflictException) {
            val paths = e.conflictingPaths.mapNotNullTo(LinkedHashSet(), VaultPath::ofOrNull)
            return PullResult.Failed(
                message = e.message ?: "Local changes would be overwritten by pull",
                conflictingPaths = paths,
                isRetryable = true,
            )
        }

        return when (mergeResult.mergeStatus) {
            MergeResult.MergeStatus.ALREADY_UP_TO_DATE -> PullResult.UpToDate

            MergeResult.MergeStatus.FAST_FORWARD,
            MergeResult.MergeStatus.FAST_FORWARD_SQUASHED,
            MergeResult.MergeStatus.MERGED,
                -> {
                val newHeadId = repo.resolve(Constants.HEAD)
                PullResult.Merged(
                    changedPaths = diffPathsInternal(repo, oldHeadId, newHeadId),
                    fromCommit = oldHeadId.name,
                    toCommit = newHeadId?.name,
                )
            }

            MergeResult.MergeStatus.MERGED_NOT_COMMITTED -> {
                val ident = PersonIdent(author.name, author.email)
                val mergeMessage = repo.readMergeCommitMsg()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Merge '$trackingRefName' into $branchName"
                val commit = git.commit()
                    .setMessage(mergeMessage)
                    .setAuthor(ident)
                    .setCommitter(ident)
                    .setSign(false)
                    .call()
                PullResult.Merged(
                    changedPaths = diffPathsInternal(repo, oldHeadId, commit.id),
                    fromCommit = oldHeadId.name,
                    toCommit = commit.id.name,
                )
            }

            MergeResult.MergeStatus.CONFLICTING -> {
                val conflictPaths = LinkedHashSet<VaultPath>().apply {
                    mergeResult.conflicts?.keys?.mapNotNullTo(this, VaultPath::ofOrNull)
                    git.status().call().conflicting.mapNotNullTo(this, VaultPath::ofOrNull)
                }
                PullResult.Conflicts(conflictPaths)
            }

            else -> {
                val checkoutConflicts = mergeResult.checkoutConflicts
                    ?.mapNotNullTo(LinkedHashSet(), VaultPath::ofOrNull)
                    .orEmpty()
                PullResult.Failed(
                    message = mergeResult.mergeStatus?.toString() ?: "Pull failed",
                    conflictingPaths = checkoutConflicts,
                )
            }
        }
    }

    private fun checkRepoMergeState(git: Git): PullResult? = when (git.repository.repositoryState) {
        RepositoryState.MERGING -> {
            val conflictPaths = git.status().call().conflicting
                .mapNotNullTo(LinkedHashSet(), VaultPath::ofOrNull)
            PullResult.Conflicts(conflictPaths)
        }
        RepositoryState.MERGING_RESOLVED -> PullResult.Failed(
            message = "Merge conflicts are resolved; commit before pulling",
        )
        else -> null
    }

    private fun computeAheadCount(git: Git, repo: Repository): Int {
        val fullBranch = repo.fullBranch?.takeIf { it.startsWith(Constants.R_HEADS) } ?: return 0
        val branchName = Repository.shortenRefName(fullBranch)
        BranchTrackingStatus.of(repo, branchName)?.let { return it.aheadCount }

        val headId = repo.resolve(Constants.HEAD) ?: return 0
        val remoteName = resolveRemoteName(git, branchName) ?: return 0
        val branchConfig = BranchConfig(repo.config, branchName)
        val trackingRefName = branchConfig.trackingBranch?.takeIf { it.isNotBlank() }
            ?: "${Constants.R_REMOTES}$remoteName/$branchName"
        val trackingId = repo.exactRef(trackingRefName)?.objectId
        if (headId == trackingId) return 0
        return countReachableCommits(repo, fromId = headId, excludeId = trackingId)
    }

    private fun countReachableCommits(
        repo: Repository,
        fromId: ObjectId,
        excludeId: ObjectId?,
        limit: Int = MAX_AHEAD_COUNT,
    ): Int = RevWalk(repo).use { walk ->
        walk.markStart(walk.parseCommit(fromId))
        if (excludeId != null) {
            walk.markUninteresting(walk.parseCommit(excludeId))
        }
        var count = 0
        val iterator = walk.iterator()
        while (iterator.hasNext() && count < limit) {
            iterator.next()
            count++
        }
        count
    }

    private fun resolveRemoteName(git: Git, branchName: String?): String? {
        if (!branchName.isNullOrBlank()) {
            val trackingRemote = BranchConfig(git.repository.config, branchName).remote
            if (!trackingRemote.isNullOrBlank()) return trackingRemote
        }
        return git.remoteList().call().firstOrNull()?.name
    }

    private fun fastForwardUnbornBranch(
        repo: Repository,
        fullBranch: String,
        targetId: ObjectId,
    ): PullResult {
        val targetTreeId = RevWalk(repo).use { revWalk ->
            revWalk.parseCommit(targetId).tree.id
        }
        val dirCache = repo.lockDirCache()
        val checkout = DirCacheCheckout(repo, dirCache, targetTreeId).apply {
            setFailOnConflict(true)
        }
        try {
            checkout.checkout()
        } catch (e: CoreCheckoutConflictException) {
            val paths = checkout.conflicts.mapNotNullTo(LinkedHashSet(), VaultPath::ofOrNull)
            return PullResult.Failed(
                message = e.message ?: "Local files would be overwritten by pull",
                conflictingPaths = paths,
                isRetryable = true,
            )
        } finally {
            dirCache.unlock()
        }

        val result = repo.updateRef(fullBranch).apply {
            setNewObjectId(targetId)
            setRefLogMessage("pull: initial fast-forward", false)
        }.update()
        if (result != RefUpdate.Result.NEW &&
            result != RefUpdate.Result.FAST_FORWARD &&
            result != RefUpdate.Result.FORCED &&
            result != RefUpdate.Result.NO_CHANGE
        ) {
            return PullResult.Failed("Failed to initialize branch $fullBranch: $result")
        }

        return PullResult.Merged(
            changedPaths = diffPathsInternal(repo, fromId = null, toId = targetId),
            fromCommit = null,
            toCommit = targetId.name,
        )
    }

    private fun diffPathsInternal(
        repo: Repository,
        fromId: ObjectId?,
        toId: ObjectId?,
    ): Set<VaultPath> {
        if (fromId == toId) return emptySet()
        val oldTree = prepareTreeParser(repo, fromId)
        val newTree = prepareTreeParser(repo, toId)
        val changed = LinkedHashSet<VaultPath>()

        DiffFormatter(DisabledOutputStream.INSTANCE).use { formatter ->
            formatter.setRepository(repo)
            formatter.isDetectRenames = true
            for (entry in formatter.scan(oldTree, newTree)) {
                if (entry.oldPath != DiffEntry.DEV_NULL) {
                    VaultPath.ofOrNull(entry.oldPath)?.let(changed::add)
                }
                if (entry.newPath != DiffEntry.DEV_NULL) {
                    VaultPath.ofOrNull(entry.newPath)?.let(changed::add)
                }
            }
        }
        return changed
    }

    private fun prepareTreeParser(repo: Repository, commitId: ObjectId?): AbstractTreeIterator {
        if (commitId == null) return EmptyTreeIterator()
        RevWalk(repo).use { revWalk ->
            val commit = revWalk.parseCommit(commitId)
            val treeId = commit.tree.id
            repo.newObjectReader().use { reader ->
                return CanonicalTreeParser(null, reader, treeId)
            }
        }
    }

    private fun RepositoryState.toGitRepoState(): GitRepoState = when (this) {
        RepositoryState.SAFE -> GitRepoState.CLEAN
        RepositoryState.MERGING -> GitRepoState.MERGING
        RepositoryState.MERGING_RESOLVED -> GitRepoState.MERGING_RESOLVED
        RepositoryState.REBASING,
        RepositoryState.REBASING_REBASING,
        RepositoryState.REBASING_MERGE,
        RepositoryState.REBASING_INTERACTIVE,
            -> GitRepoState.REBASING
        else -> GitRepoState.OTHER
    }

    private companion object {
        const val DEFAULT_BRANCH = "main"
        const val MAX_AHEAD_COUNT = 100
    }
}
