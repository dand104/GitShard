package io.gitshard.gitshard.testutil

import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.git.CommitResult
import io.gitshard.gitshard.git.FetchResult
import io.gitshard.gitshard.git.GitAuthor
import io.gitshard.gitshard.git.GitClient
import io.gitshard.gitshard.git.GitCommit
import io.gitshard.gitshard.git.GitCredentials
import io.gitshard.gitshard.git.GitRepoState
import io.gitshard.gitshard.git.GitStatusSnapshot
import io.gitshard.gitshard.git.PullResult
import io.gitshard.gitshard.git.PushResult
import java.io.File

class FakeGitClient(
    private val onInit: suspend (File, String) -> Unit = { _, _ -> },
    private val onClone: suspend (String, File, GitCredentials, String?) -> Unit = { _, _, _, _ -> },
    private val onIsRepo: (File) -> Boolean = { true },
    private val onStatus: suspend (File) -> GitStatusSnapshot = {
        GitStatusSnapshot("main", GitRepoState.CLEAN, emptyList(), emptySet())
    },
    private val onCommit: suspend (File, String?, GitAuthor) -> CommitResult = { _, _, _ ->
        CommitResult.NothingToCommit
    },
    private val onFetch: suspend (File, GitCredentials) -> FetchResult = { _, _ -> FetchResult.Fetched },
    private val onMergeFetched: (suspend (File, GitAuthor) -> PullResult)? = null,
    private val onPull: suspend (File, GitCredentials, GitAuthor) -> PullResult = { _, _, _ -> PullResult.UpToDate },
    private val onPush: suspend (File, GitCredentials) -> PushResult = { _, _ -> PushResult.UpToDate },
    private val onDiffPaths: suspend (File, String?, String) -> Set<VaultPath> = { _, _, _ -> emptySet() },
    private val onLog: suspend (File, Int) -> List<GitCommit> = { _, _ -> emptyList() },
    private val onMarkResolved: suspend (File, VaultPath, Boolean) -> Unit = { _, _, _ -> },
    private val onAbortMerge: suspend (File) -> Unit = {},
    private val onSetRemoteUrl: suspend (File, String?, String) -> Unit = { _, _, _ -> },
    private val onClearStaleLocks: suspend (File) -> Boolean = { false },
    private val onReleaseLock: suspend (File) -> Unit = {},
) : GitClient {
    override suspend fun init(repoDir: File, defaultBranch: String) = onInit(repoDir, defaultBranch)

    override suspend fun clone(
        remoteUrl: String,
        targetDir: File,
        credentials: GitCredentials,
        branch: String?,
    ) = onClone(remoteUrl, targetDir, credentials, branch)

    override suspend fun isGitRepository(dir: File): Boolean = onIsRepo(dir)

    override suspend fun status(repoDir: File): GitStatusSnapshot = onStatus(repoDir)

    override suspend fun commitAllIfDirty(
        repoDir: File,
        message: String?,
        author: GitAuthor,
    ): CommitResult = onCommit(repoDir, message, author)

    override suspend fun fetch(repoDir: File, credentials: GitCredentials): FetchResult =
        onFetch(repoDir, credentials)

    override suspend fun mergeFetched(repoDir: File, author: GitAuthor): PullResult =
        onMergeFetched?.invoke(repoDir, author) ?: onPull(repoDir, GitCredentials.None, author)

    override suspend fun pull(
        repoDir: File,
        credentials: GitCredentials,
        author: GitAuthor,
    ): PullResult = onPull(repoDir, credentials, author)

    override suspend fun push(repoDir: File, credentials: GitCredentials): PushResult =
        onPush(repoDir, credentials)

    override suspend fun diffPaths(repoDir: File, fromCommit: String?, toCommit: String): Set<VaultPath> =
        onDiffPaths(repoDir, fromCommit, toCommit)

    override suspend fun log(repoDir: File, limit: Int): List<GitCommit> = onLog(repoDir, limit)
    override suspend fun markResolved(repoDir: File, path: VaultPath, deleted: Boolean) = onMarkResolved(repoDir, path, deleted)
    override suspend fun abortMerge(repoDir: File) = onAbortMerge(repoDir)
    override suspend fun setRemoteUrl(repoDir: File, remoteUrl: String?, defaultBranch: String) =
        onSetRemoteUrl(repoDir, remoteUrl, defaultBranch)
    override suspend fun clearStaleLocks(repoDir: File): Boolean = onClearStaleLocks(repoDir)
    override suspend fun releaseLock(repoDir: File) = onReleaseLock(repoDir)
}
