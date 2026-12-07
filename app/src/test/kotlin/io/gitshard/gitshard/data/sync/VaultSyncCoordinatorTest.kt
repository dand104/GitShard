package io.gitshard.gitshard.data.sync

import androidx.datastore.preferences.core.emptyPreferences
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.AtomicFileWriter
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.CredentialsStore
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryState
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.git.CommitResult
import io.gitshard.gitshard.git.FetchResult
import io.gitshard.gitshard.git.GitAuthor
import io.gitshard.gitshard.git.GitClient
import io.gitshard.gitshard.git.GitCommit
import io.gitshard.gitshard.git.GitCredentials
import io.gitshard.gitshard.git.GitErrorKind
import io.gitshard.gitshard.git.GitException
import io.gitshard.gitshard.git.GitRepoState
import io.gitshard.gitshard.git.GitStatusSnapshot
import io.gitshard.gitshard.git.PullResult
import io.gitshard.gitshard.git.PushResult
import io.gitshard.gitshard.git.SyncResult
import io.gitshard.gitshard.git.jgit.JGitClient
import io.gitshard.gitshard.testutil.InMemoryDataStore
import io.gitshard.gitshard.testutil.IsolatedJGitRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.eclipse.jgit.api.Git
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.GeneralSecurityException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class VaultSyncCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val isolatedJGit = IsolatedJGitRule()

    private val fixedClock: Clock = Clock.fixed(Instant.parse("2026-11-27T21:00:00Z"), ZoneOffset.UTC)

    @Test
    fun `commits pulls reindexes changed paths and pushes end to end with JGit`() = runTest {
        val dispatchers = testDispatchers()
        val gitClient = JGitClient(dispatchers)
        val (desktopDir, mobileDir, remoteUri) = createPairedJGitRepos(gitClient)

        AtomicFileWriter.writeText(File(desktopDir, "RemoteNote.md"), "# From Desktop\n")
        gitClient.commitAllIfDirty(desktopDir, "Add RemoteNote")
        assertEquals(PushResult.Pushed, gitClient.push(desktopDir))

        AtomicFileWriter.writeText(File(mobileDir, "MobileNote.md"), "# From Mobile\n")

        val reindexed = ArrayList<Set<VaultPath>>()
        val harness = createHarness(
            gitClient = gitClient,
            dispatchers = dispatchers,
            onReindex = { _, _, paths -> reindexed.add(paths.toSet()) },
        )
        harness.registry.upsert(
            VaultConfig(id = "v1", name = "Notes", rootPath = mobileDir.path, remoteUrl = remoteUri),
            setActive = true,
        )

        val result = harness.coordinator.sync("v1")
        assertTrue(result is SyncResult.Synced)
        result as SyncResult.Synced
        assertTrue(result.pushed)
        assertEquals(setOf(VaultPath.of("RemoteNote.md")), result.pulledPaths)
        assertEquals(listOf(setOf(VaultPath.of("RemoteNote.md"))), reindexed)
        assertTrue(harness.coordinator.observeState("v1").first() is VaultSyncState.Synced)

        assertTrue(gitClient.pull(desktopDir) is PullResult.Merged)
        assertEquals("# From Mobile\n", File(desktopDir, "MobileNote.md").readText())

        // Subsequent sync with no changes reports UpToDate and skips reindex.
        assertEquals(SyncResult.UpToDate, harness.coordinator.sync("v1"))
        assertEquals(1, reindexed.size)
    }

    @Test
    fun `reindexes cleanly merged files alongside conflicts during conflicting pull`() = runTest {
        val dispatchers = testDispatchers()
        val gitClient = JGitClient(dispatchers)
        val (desktopDir, mobileDir, remoteUri) = createPairedJGitRepos(gitClient)

        // Desktop edits Home.md (will conflict) AND adds CleanFromDesktop.md (will merge cleanly).
        AtomicFileWriter.writeText(File(desktopDir, "Home.md"), "# Home\nDesktop version\n")
        AtomicFileWriter.writeText(File(desktopDir, "CleanFromDesktop.md"), "# Clean Note\n")
        gitClient.commitAllIfDirty(desktopDir, "Desktop edits")
        assertEquals(PushResult.Pushed, gitClient.push(desktopDir))

        AtomicFileWriter.writeText(File(mobileDir, "Home.md"), "# Home\nMobile version\n")

        val reindexed = ArrayList<Set<VaultPath>>()
        val harness = createHarness(
            gitClient = gitClient,
            dispatchers = dispatchers,
            onReindex = { _, _, paths -> reindexed.add(paths.toSet()) },
        )
        harness.registry.upsert(VaultConfig(id = "v1", name = "Notes", rootPath = mobileDir.path, remoteUrl = remoteUri))

        val result = harness.coordinator.sync("v1")
        assertEquals(SyncResult.Conflicts(setOf(VaultPath.of("Home.md"))), result)
        assertEquals(1, reindexed.size)
        assertTrue(VaultPath.of("CleanFromDesktop.md") in reindexed.single())
        assertTrue(VaultPath.of("Home.md") in reindexed.single())
        val state = harness.coordinator.observeState("v1").first()
        assertTrue(state is VaultSyncState.Conflicts && state.paths == setOf(VaultPath.of("Home.md")))
    }

    @Test
    fun `commits locally and skips push when vault has no remote`() = runTest {
        val dispatchers = testDispatchers()
        val gitClient = JGitClient(dispatchers)
        val localDir = tempFolder.newFolder("local-only")
        gitClient.init(localDir)

        val harness = createHarness(gitClient = gitClient, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Local", rootPath = localDir.path))

        assertEquals(SyncResult.UpToDate, harness.coordinator.sync("v1"))

        AtomicFileWriter.writeText(File(localDir, "Idea.md"), "# Idea\n")
        val synced = harness.coordinator.sync("v1")
        assertTrue(synced is SyncResult.Synced)
        synced as SyncResult.Synced
        assertTrue(synced.commitId != null)
        assertFalse(synced.pushed)
        assertTrue(synced.pulledPaths.isEmpty())
        assertTrue(gitClient.status(localDir).isClean)
    }

    @Test
    fun `stops before pull and push when unresolved conflicts already exist`() = runTest {
        val dispatchers = testDispatchers()
        val vaultDir = tempFolder.newFolder("existing-conflicts")
        val conflicted = setOf(VaultPath.of("Broken.md"))
        var pullCalled = false
        var pushCalled = false

        val fakeGit = FakeGitClient(
            onCommit = { _, _, _ -> CommitResult.HasConflicts(conflicted) },
            onPull = { _, _, _ ->
                pullCalled = true
                PullResult.UpToDate
            },
            onPush = { _, _ ->
                pushCalled = true
                PushResult.Pushed
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Main", rootPath = vaultDir.path))

        assertEquals(SyncResult.Conflicts(conflicted), harness.coordinator.sync("v1"))
        assertFalse(pullCalled)
        assertFalse(pushCalled)
        assertTrue(harness.coordinator.observeState("v1").first() is VaultSyncState.Conflicts)
    }

    @Test
    fun `retries push once on non-fast-forward and marks exhausted retries as retryable`() = runTest {
        val dispatchers = testDispatchers()
        val vaultDir = tempFolder.newFolder("vault-retry")
        val remoteAdded = VaultPath.of("Remote.md")
        var pullCalls = 0
        var pushCalls = 0
        var alwaysRejectPush = false
        val reindexed = ArrayList<Set<VaultPath>>()

        val fakeGit = FakeGitClient(
            onCommit = { _, _, _ -> CommitResult.Committed("abc123", changedCount = 1) },
            onPull = { _, _, _ ->
                pullCalls++
                if (pullCalls == 2) PullResult.Merged(setOf(remoteAdded), "abc123", "def456") else PullResult.UpToDate
            },
            onPush = { _, _ ->
                pushCalls++
                if (alwaysRejectPush || pushCalls == 1) {
                    PushResult.RejectedNonFastForward("non-fast-forward")
                } else {
                    PushResult.Pushed
                }
            },
        )
        val harness = createHarness(
            gitClient = fakeGit,
            dispatchers = dispatchers,
            onReindex = { _, _, paths -> reindexed.add(paths.toSet()) },
        )
        harness.registry.upsert(VaultConfig(id = "v1", name = "Main", rootPath = vaultDir.path))

        val succeeded = harness.coordinator.sync("v1")
        assertTrue(succeeded is SyncResult.Synced && succeeded.pushed && succeeded.pulledPaths == setOf(remoteAdded))
        assertEquals(2, pullCalls)
        assertEquals(2, pushCalls)
        assertEquals(listOf(setOf(remoteAdded)), reindexed)

        alwaysRejectPush = true
        val exhausted = harness.coordinator.sync("v1")
        assertTrue(exhausted is SyncResult.Error && exhausted.isRetryable)
        assertTrue(harness.coordinator.observeState("v1").first() is VaultSyncState.Failed)
    }

    @Test
    fun `serializes concurrent syncs per vault without blocking other vaults`() = runTest {
        val dispatchers = testDispatchers()
        val dir1 = tempFolder.newFolder("vault-1")
        val dir2 = tempFolder.newFolder("vault-2")

        val firstEnteredPull = CompletableDeferred<Unit>()
        val releaseFirstPull = CompletableDeferred<Unit>()
        val inFlightV1 = AtomicInteger(0)
        var maxOverlapV1 = 0

        val fakeGit = FakeGitClient(
            onPull = { repoDir, _, _ ->
                if (repoDir.canonicalPath == dir1.canonicalPath) {
                    maxOverlapV1 = maxOf(maxOverlapV1, inFlightV1.incrementAndGet())
                    firstEnteredPull.complete(Unit)
                    releaseFirstPull.await()
                    inFlightV1.decrementAndGet()
                }
                PullResult.UpToDate
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "One", rootPath = dir1.path))
        harness.registry.upsert(VaultConfig(id = "v2", name = "Two", rootPath = dir2.path))

        val firstV1 = async { harness.coordinator.sync("v1") }
        firstEnteredPull.await()

        val secondV1 = async { harness.coordinator.sync("v1") }
        runCurrent()
        assertFalse(secondV1.isCompleted)

        assertEquals(SyncResult.UpToDate, harness.coordinator.sync("v2"))

        releaseFirstPull.complete(Unit)
        assertEquals(SyncResult.UpToDate, firstV1.await())
        assertEquals(SyncResult.UpToDate, secondV1.await())
        assertEquals(1, maxOverlapV1)
    }

    @Test
    fun `batches foreground edits on session interval without resetting on new edits and recovers from transient errors`() = runTest {
        val dispatchers = testDispatchers()
        val vaultDir = tempFolder.newFolder("vault-session-interval")
        var syncCount = 0

        val fakeGit = FakeGitClient(
            onPull = { _, _, _ ->
                syncCount++
                if (syncCount == 1) throw GitException(GitErrorKind.NETWORK, "Offline")
                PullResult.UpToDate
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.prefs.setSessionSyncIntervalMinutes(5)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Main", rootPath = vaultDir.path))
        harness.coordinator.onAppForeground()
        runCurrent()

        harness.coordinator.markVaultDirty("v1")
        runCurrent()
        assertTrue(harness.coordinator.observeHasPendingChanges("v1").first())
        advanceTimeBy(3.minutes)
        runCurrent()
        assertEquals(0, syncCount)

        // Additional edits during the same session do not push back the backup deadline.
        harness.coordinator.markVaultDirty("v1")
        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(1, syncCount)
        assertTrue(harness.coordinator.observeState("v1").first() is VaultSyncState.Failed)
        assertTrue(harness.coordinator.observeHasPendingChanges("v1").first())

        // Retryable failure re-arms for the next interval and clears pending state on recovery.
        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(2, syncCount)
        assertTrue(harness.coordinator.observeState("v1").first() is VaultSyncState.Synced)
        assertFalse(harness.coordinator.observeHasPendingChanges("v1").first())

        // Manual sync cancels pending session timer and clears dirty state.
        harness.coordinator.markVaultDirty("v1")
        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(SyncResult.UpToDate, harness.coordinator.sync("v1"))
        assertEquals(3, syncCount)
        assertFalse(harness.coordinator.observeHasPendingChanges("v1").first())
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(3, syncCount)
    }

    @Test
    fun `enqueues delayed background session sync on stop cancels on quick return and respects autoSync settings`() = runTest {
        val dispatchers = testDispatchers()
        val localDir = tempFolder.newFolder("vault-local-bg")
        val remoteDir = tempFolder.newFolder("vault-remote-bg")
        val scheduler = RecordingBackgroundSyncScheduler()
        var syncCalls = 0

        val fakeGit = FakeGitClient(
            onPull = { _, _, _ ->
                syncCalls++
                PullResult.UpToDate
            },
        )
        val harness = createHarness(
            gitClient = fakeGit,
            dispatchers = dispatchers,
            backgroundScheduler = scheduler,
        )
        harness.prefs.setSessionSyncIntervalMinutes(10)
        harness.registry.upsert(VaultConfig(id = "local", name = "Local", rootPath = localDir.path))
        harness.registry.upsert(
            VaultConfig(
                id = "remote",
                name = "Remote",
                rootPath = remoteDir.path,
                remoteUrl = "https://example.com/vault.git",
            ),
        )

        harness.coordinator.onAppForeground()
        runCurrent()
        assertEquals(1, scheduler.cancelCalls)

        // Leaving with no dirty vaults does not schedule background work.
        harness.coordinator.onAppBackground()
        runCurrent()
        assertTrue(scheduler.enqueued.isEmpty())

        harness.coordinator.onAppForeground()
        runCurrent()
        harness.coordinator.markVaultDirty("local")
        runCurrent()

        // Leaving with only a local-only vault schedules background sync without network requirement.
        harness.coordinator.onAppBackground()
        runCurrent()
        assertEquals(1, scheduler.enqueued.size)
        assertEquals(setOf("local"), scheduler.enqueued.last().vaultIds)
        assertEquals(VaultSyncCoordinator.BACKGROUND_SYNC_DELAY_SECONDS, scheduler.enqueued.last().delaySeconds)
        assertFalse(scheduler.enqueued.last().requiresNetwork)

        // Quick return to app cancels delayed WorkManager task without committing.
        val cancelsBeforeReturn = scheduler.cancelCalls
        harness.coordinator.onAppForeground()
        runCurrent()
        assertEquals(cancelsBeforeReturn + 1, scheduler.cancelCalls)
        assertEquals(0, syncCalls)

        // Late disk flush after ON_STOP still enqueues WorkManager task including remote network requirement.
        harness.coordinator.onAppBackground()
        runCurrent()
        harness.coordinator.markVaultDirty("remote")
        runCurrent()
        val latest = scheduler.enqueued.last()
        assertEquals(setOf("local", "remote"), latest.vaultIds)
        assertTrue(latest.requiresNetwork)

        // Setting session interval to Off disables foreground timer while keeping background sync.
        harness.coordinator.onAppForeground()
        harness.prefs.setSessionSyncIntervalMinutes(0)
        runCurrent()
        advanceTimeBy(20.minutes)
        runCurrent()
        assertEquals(0, syncCalls)

        // Disabling autoSync suppresses background enqueue and cancels pending session work.
        harness.prefs.setAutoSyncEnabled(false)
        runCurrent()
        val enqueuedBeforeDisable = scheduler.enqueued.size
        harness.coordinator.onAppBackground()
        runCurrent()
        assertEquals(enqueuedBeforeDisable, scheduler.enqueued.size)
    }

    @Test
    fun `syncVaults syncs only requested vaults`() = runTest {
        val dispatchers = testDispatchers()
        val dir1 = tempFolder.newFolder("vault-s1")
        val dir2 = tempFolder.newFolder("vault-s2")
        val syncedDirs = ArrayList<String>()

        val fakeGit = FakeGitClient(
            onPull = { dir, _, _ ->
                syncedDirs.add(dir.name)
                PullResult.UpToDate
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "One", rootPath = dir1.path))
        harness.registry.upsert(VaultConfig(id = "v2", name = "Two", rootPath = dir2.path))

        val results = harness.coordinator.syncVaults(listOf("v2", "missing"))
        assertEquals(setOf("v2"), results.keys)
        assertEquals(listOf("vault-s2"), syncedDirs)
    }

    @Test
    fun `syncAll skips non-git folders and continues syncing after a vault fails`() = runTest {
        val dispatchers = testDispatchers()
        val plainDir = tempFolder.newFolder("not-a-repo")
        val failingDir = tempFolder.newFolder("failing-repo")
        val healthyDir = tempFolder.newFolder("healthy-repo")

        val fakeGit = FakeGitClient(
            onIsRepo = { dir -> dir.canonicalPath != plainDir.canonicalPath },
            onPull = { dir, _, _ ->
                if (dir.canonicalPath == failingDir.canonicalPath) {
                    throw GitException(GitErrorKind.NETWORK, "Timeout")
                }
                PullResult.UpToDate
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "plain", name = "Plain", rootPath = plainDir.path))
        harness.registry.upsert(VaultConfig(id = "bad", name = "Bad", rootPath = failingDir.path))
        harness.registry.upsert(VaultConfig(id = "good", name = "Good", rootPath = healthyDir.path))

        val results = harness.coordinator.syncAll()
        assertEquals(setOf("bad", "good"), results.keys)
        val bad = results["bad"] as SyncResult.Error
        assertTrue(bad.isRetryable)
        assertEquals(SyncResult.UpToDate, results["good"])
    }

    @Test
    fun `fails fast on unreadable credentials and preserves GitException retryability`() = runTest {
        val dispatchers = testDispatchers()
        val vaultDir = tempFolder.newFolder("vault-creds")
        var gitCalled = false
        val fakeGit = FakeGitClient(
            onCommit = { _, _, _ ->
                gitCalled = true
                throw GitException(GitErrorKind.AUTH, "Unauthorized")
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers, failDecrypt = true)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Main", rootPath = vaultDir.path))
        harness.credentials.save("v1", GitCredentials.HttpsToken("ghp_123"))

        val decryptError = harness.coordinator.sync("v1")
        assertTrue(decryptError is SyncResult.Error)
        decryptError as SyncResult.Error
        assertTrue(decryptError.cause is GeneralSecurityException)
        assertFalse(decryptError.isRetryable)
        assertFalse(gitCalled)

        harness.credentials.clear("v1")
        val authError = harness.coordinator.sync("v1")
        assertTrue(authError is SyncResult.Error && !authError.isRetryable)
        assertTrue(gitCalled)
    }

    @Test
    fun `allows worktree writes during fetch re-commits before merge and emits externalChanges`() = runTest {
        val dispatchers = testDispatchers()
        val gitClient = JGitClient(dispatchers)
        val (desktopDir, mobileDir, remoteUri) = createPairedJGitRepos(gitClient)

        AtomicFileWriter.writeText(File(desktopDir, "RemoteNote.md"), "# From Desktop\n")
        gitClient.commitAllIfDirty(desktopDir, "Desktop change")
        assertEquals(PushResult.Pushed, gitClient.push(desktopDir))

        val fetchEntered = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        val lockManager = VaultLockManager()

        val gatedGit = object : GitClient by gitClient {
            override suspend fun fetch(repoDir: File, credentials: GitCredentials): FetchResult {
                fetchEntered.complete(Unit)
                releaseFetch.await()
                return gitClient.fetch(repoDir, credentials)
            }
        }

        val harness = createHarness(
            gitClient = gatedGit,
            dispatchers = dispatchers,
            lockManager = lockManager,
        )
        harness.registry.upsert(
            VaultConfig(id = "v1", name = "Notes", rootPath = mobileDir.path, remoteUrl = remoteUri),
        )

        val emitted = ArrayList<VaultExternalChange>()
        val collectJob = launch { harness.coordinator.externalChanges.collect(emitted::add) }
        runCurrent()

        val syncJob = async { harness.coordinator.sync("v1") }
        fetchEntered.await()

        lockManager.withWorkTreeLock("v1") {
            AtomicFileWriter.writeText(File(mobileDir, "DuringFetch.md"), "# Edited mid-fetch\n")
            lockManager.markMutated("v1")
        }

        releaseFetch.complete(Unit)
        val result = syncJob.await()
        runCurrent()
        collectJob.cancel()

        assertTrue(result is SyncResult.Synced && result.pushed)
        assertEquals(setOf(VaultPath.of("RemoteNote.md")), emitted.single().paths)
        assertTrue(gitClient.status(mobileDir).isClean)
        assertEquals("# Edited mid-fetch\n", File(mobileDir, "DuringFetch.md").readText())
    }

    @Test
    fun `skips redundant pre-merge commit when worktree is untouched during fetch`() = runTest {
        val dispatchers = testDispatchers()
        val vaultDir = tempFolder.newFolder("vault-no-extra-commit")
        var commitCalls = 0

        val fakeGit = FakeGitClient(
            onCommit = { _, _, _ ->
                commitCalls++
                CommitResult.NothingToCommit
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Main", rootPath = vaultDir.path))

        assertEquals(SyncResult.UpToDate, harness.coordinator.sync("v1"))
        assertEquals(1, commitCalls)
    }

    @Test
    fun `emits conflict externalChange when mid-fetch edit collides with remote edit on same file`() = runTest {
        val dispatchers = testDispatchers()
        val gitClient = JGitClient(dispatchers)
        val (desktopDir, mobileDir, remoteUri) = createPairedJGitRepos(gitClient)

        AtomicFileWriter.writeText(File(desktopDir, "Home.md"), "# Home\nDesktop edit\n")
        gitClient.commitAllIfDirty(desktopDir, "Desktop edit")
        assertEquals(PushResult.Pushed, gitClient.push(desktopDir))

        val fetchEntered = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        val lockManager = VaultLockManager()

        val gatedGit = object : GitClient by gitClient {
            override suspend fun fetch(repoDir: File, credentials: GitCredentials): FetchResult {
                fetchEntered.complete(Unit)
                releaseFetch.await()
                return gitClient.fetch(repoDir, credentials)
            }
        }

        val harness = createHarness(
            gitClient = gatedGit,
            dispatchers = dispatchers,
            lockManager = lockManager,
        )
        harness.registry.upsert(
            VaultConfig(id = "v1", name = "Notes", rootPath = mobileDir.path, remoteUrl = remoteUri),
        )

        val emitted = ArrayList<VaultExternalChange>()
        val collectJob = launch { harness.coordinator.externalChanges.collect(emitted::add) }
        runCurrent()

        val syncJob = async { harness.coordinator.sync("v1") }
        fetchEntered.await()

        lockManager.withWorkTreeLock("v1") {
            AtomicFileWriter.writeText(File(mobileDir, "Home.md"), "# Home\nMobile mid-fetch edit\n")
            lockManager.markMutated("v1")
        }

        releaseFetch.complete(Unit)
        val result = syncJob.await()
        runCurrent()
        collectJob.cancel()

        assertEquals(SyncResult.Conflicts(setOf(VaultPath.of("Home.md"))), result)
        val change = emitted.single()
        assertTrue(change.isConflict)
        assertTrue(VaultPath.of("Home.md") in change.paths)
    }

    @Test
    fun `restores previous state on coroutine cancellation`() = runTest {
        val dispatchers = testDispatchers()
        val vaultDir = tempFolder.newFolder("vault-cancel")
        val pullEntered = CompletableDeferred<Unit>()
        val neverComplete = CompletableDeferred<Unit>()

        val fakeGit = FakeGitClient(
            onPull = { _, _, _ ->
                pullEntered.complete(Unit)
                neverComplete.await()
                PullResult.UpToDate
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Main", rootPath = vaultDir.path))

        val job = launch { harness.coordinator.sync("v1") }
        pullEntered.await()
        assertEquals(VaultSyncState.Syncing(SyncPhase.PULLING), harness.coordinator.observeState("v1").first())

        job.cancel()
        job.join()
        assertEquals(VaultSyncState.Idle, harness.coordinator.observeState("v1").first())
    }

    @Test
    fun `resolveConflict completes merge and pushes after last conflict is resolved`() = runTest {
        val dispatchers = testDispatchers()
        val gitClient = JGitClient(dispatchers)
        val (desktopDir, mobileDir, remoteUri) = createPairedJGitRepos(gitClient)

        AtomicFileWriter.writeText(File(desktopDir, "Home.md"), "# Home\nDesktop\n")
        File(desktopDir, "pic.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x00, 0x01))
        gitClient.commitAllIfDirty(desktopDir, "Desktop edits")
        assertEquals(PushResult.Pushed, gitClient.push(desktopDir))

        AtomicFileWriter.writeText(File(mobileDir, "Home.md"), "# Home\nMobile\n")
        File(mobileDir, "pic.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x00, 0x02))

        val reindexed = ArrayList<Set<VaultPath>>()
        val harness = createHarness(
            gitClient = gitClient,
            dispatchers = dispatchers,
            onReindex = { _, _, paths -> reindexed.add(paths.toSet()) },
        )
        harness.registry.upsert(
            VaultConfig(id = "v1", name = "Notes", rootPath = mobileDir.path, remoteUrl = remoteUri),
        )

        val initial = harness.coordinator.sync("v1")
        assertEquals(
            SyncResult.Conflicts(setOf(VaultPath.of("Home.md"), VaultPath.of("pic.png"))),
            initial,
        )

        val loaded = harness.coordinator.loadConflicts("v1")
        assertEquals(2, loaded.size)

        val afterText = harness.coordinator.resolveConflict(
            vaultId = "v1",
            path = VaultPath.of("Home.md"),
            deleted = false,
            resolvedContent = "# Home\nResolved\n",
        )
        assertEquals(SyncResult.Conflicts(setOf(VaultPath.of("pic.png"))), afterText)
        assertTrue(harness.coordinator.observeState("v1").first() is VaultSyncState.Conflicts)

        val afterBinary = harness.coordinator.resolveConflict(
            vaultId = "v1",
            path = VaultPath.of("pic.png"),
            deleted = true,
        )
        assertTrue(afterBinary is SyncResult.Synced && afterBinary.pushed)
        assertTrue(harness.coordinator.observeState("v1").first() is VaultSyncState.Synced)
        assertTrue(harness.coordinator.lastSyncedAt("v1") != null)
        assertFalse(File(mobileDir, "pic.png").exists())
        assertEquals("# Home\nResolved\n", File(mobileDir, "Home.md").readText())
        assertTrue(VaultPath.of("Home.md") in reindexed.flatten())
        assertTrue(VaultPath.of("pic.png") in reindexed.flatten())
    }

    @Test
    fun `abortMerge reverts conflicted and merged files and clears conflict state`() = runTest {
        val dispatchers = testDispatchers()
        val gitClient = JGitClient(dispatchers)
        val (desktopDir, mobileDir, remoteUri) = createPairedJGitRepos(gitClient)

        AtomicFileWriter.writeText(File(desktopDir, "Home.md"), "# Home\nDesktop\n")
        AtomicFileWriter.writeText(File(desktopDir, "CleanFromDesktop.md"), "# Clean\n")
        gitClient.commitAllIfDirty(desktopDir, "Desktop")
        assertEquals(PushResult.Pushed, gitClient.push(desktopDir))

        AtomicFileWriter.writeText(File(mobileDir, "Home.md"), "# Home\nMobile\n")
        val reindexed = ArrayList<Set<VaultPath>>()
        val harness = createHarness(
            gitClient = gitClient,
            dispatchers = dispatchers,
            onReindex = { _, _, paths -> reindexed.add(paths.toSet()) },
        )
        harness.registry.upsert(
            VaultConfig(id = "v1", name = "Notes", rootPath = mobileDir.path, remoteUrl = remoteUri),
        )

        assertTrue(harness.coordinator.sync("v1") is SyncResult.Conflicts)
        reindexed.clear()

        val emitted = ArrayList<VaultExternalChange>()
        val collectJob = launch { harness.coordinator.externalChanges.collect(emitted::add) }
        runCurrent()

        val aborted = harness.coordinator.abortMerge("v1")
        runCurrent()
        collectJob.cancel()

        assertEquals(SyncResult.UpToDate, aborted)
        assertEquals(VaultSyncState.Idle, harness.coordinator.observeState("v1").first())
        assertFalse(File(mobileDir, "CleanFromDesktop.md").exists())
        assertEquals("# Home\nMobile\n", File(mobileDir, "Home.md").readText())
        assertTrue(gitClient.status(mobileDir).isClean)
        assertEquals(setOf(VaultPath.of("Home.md"), VaultPath.of("CleanFromDesktop.md")), reindexed.single())
        assertEquals(setOf(VaultPath.of("Home.md"), VaultPath.of("CleanFromDesktop.md")), emitted.single().paths)
    }

    @Test
    fun `exposes errorKind LOCK preserves lastSyncedAt and recovers via clearStaleLockAndSync`() = runTest {
        val dispatchers = testDispatchers()
        val gitClient = JGitClient(dispatchers)
        val vaultDir = tempFolder.newFolder("stale-lock-vault")
        gitClient.init(vaultDir)

        val harness = createHarness(gitClient = gitClient, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Local", rootPath = vaultDir.path))

        assertEquals(SyncResult.UpToDate, harness.coordinator.sync("v1"))
        val syncedAt = harness.coordinator.observeLastSyncedAt("v1").first()
        assertEquals(fixedClock.millis(), syncedAt)

        AtomicFileWriter.writeText(File(vaultDir, "Note.md"), "# Locked\n")
        File(vaultDir, ".git/index.lock").writeText("stale")

        val lockError = harness.coordinator.sync("v1")
        assertTrue(lockError is SyncResult.Error && lockError.isRetryable)
        val failedState = harness.coordinator.observeState("v1").first() as VaultSyncState.Failed
        assertEquals(GitErrorKind.LOCK, failedState.errorKind)
        assertEquals(syncedAt, failedState.lastSyncedAtEpochMillis)

        val recovered = harness.coordinator.clearStaleLockAndSync("v1", commitMessage = "Recovered commit")
        assertTrue(recovered is SyncResult.Synced)
        assertTrue(harness.coordinator.observeState("v1").first() is VaultSyncState.Synced)
        assertEquals("Recovered commit", gitClient.log(vaultDir, limit = 1).single().shortMessage)
    }

    @Test
    fun `clearVaultState cancels in-flight sync and clears tracked state`() = runTest {
        val dispatchers = testDispatchers()
        val vaultDir = tempFolder.newFolder("vault-clear")
        val pullEntered = CompletableDeferred<Unit>()
        val neverComplete = CompletableDeferred<Unit>()

        val fakeGit = FakeGitClient(
            onPull = { _, _, _ ->
                pullEntered.complete(Unit)
                neverComplete.await()
                PullResult.UpToDate
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Main", rootPath = vaultDir.path))

        val job = launch { harness.coordinator.sync("v1") }
        pullEntered.await()

        harness.coordinator.clearVaultState("v1")
        job.join()
        assertEquals(VaultSyncState.Idle, harness.coordinator.observeState("v1").first())
        assertEquals(null, harness.coordinator.lastSyncedAt("v1"))
    }

    @Test
    fun `resolveConflict keeps Conflicts state when markResolved fails while conflicts remain`() = runTest {
        val dispatchers = testDispatchers()
        val vaultDir = tempFolder.newFolder("vault-resolve-fail")
        val path = VaultPath.of("Missing.md")

        val fakeGit = FakeGitClient(
            onCommit = { _, _, _ -> CommitResult.HasConflicts(setOf(path)) },
            onStatus = {
                GitStatusSnapshot("main", GitRepoState.MERGING, emptyList(), setOf(path))
            },
            onMarkResolved = { _, _, _ ->
                throw IllegalArgumentException("File does not exist")
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "Main", rootPath = vaultDir.path))

        assertEquals(SyncResult.Conflicts(setOf(path)), harness.coordinator.sync("v1"))
        val failedResolve = harness.coordinator.resolveConflict("v1", path, deleted = false)
        assertTrue(failedResolve is SyncResult.Error)
        assertEquals(
            VaultSyncState.Conflicts(fixedClock.millis(), setOf(path)),
            harness.coordinator.observeState("v1").first(),
        )
    }

    @Test
    fun `syncAll skips vault removed concurrently while waiting on syncLock`() = runTest {
        val dispatchers = testDispatchers()
        val dir1 = tempFolder.newFolder("vault-race-1")
        val pullEntered = CompletableDeferred<Unit>()
        val releasePull = CompletableDeferred<Unit>()
        var pulls = 0

        val fakeGit = FakeGitClient(
            onPull = { _, _, _ ->
                pulls++
                pullEntered.complete(Unit)
                releasePull.await()
                PullResult.UpToDate
            },
        )
        val harness = createHarness(gitClient = fakeGit, dispatchers = dispatchers)
        harness.registry.upsert(VaultConfig(id = "v1", name = "One", rootPath = dir1.path))

        val syncAllJob = launch { harness.coordinator.syncAll() }
        pullEntered.await()

        val secondSyncAll = launch { harness.coordinator.syncAll() }
        runCurrent()
        harness.registry.remove("v1")
        releasePull.complete(Unit)

        syncAllJob.join()
        secondSyncAll.join()
        assertEquals(1, pulls)
    }

    private suspend fun createPairedJGitRepos(gitClient: JGitClient): Triple<File, File, String> {
        val bareRemote = tempFolder.newFolder("remote.git")
        Git.init().setDirectory(bareRemote).setBare(true).setInitialBranch("main").call().close()
        val remoteUri = bareRemote.toURI().toString()

        val desktopDir = File(tempFolder.root, "desktop")
        val mobileDir = File(tempFolder.root, "mobile")
        gitClient.clone(remoteUri, desktopDir)
        AtomicFileWriter.writeText(File(desktopDir, "Home.md"), "# Home\n")
        gitClient.commitAllIfDirty(desktopDir, "Initial commit")
        assertEquals(PushResult.Pushed, gitClient.push(desktopDir))
        gitClient.clone(remoteUri, mobileDir)
        return Triple(desktopDir, mobileDir, remoteUri)
    }

    private fun TestScope.testDispatchers(): AppDispatchers {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher)
    }

    private fun TestScope.createHarness(
        gitClient: GitClient,
        dispatchers: AppDispatchers,
        lockManager: VaultLockManager = VaultLockManager(),
        backgroundScheduler: BackgroundSyncScheduler = NoOpBackgroundSyncScheduler,
        failDecrypt: Boolean = false,
        onReindex: suspend (String, File, Collection<VaultPath>) -> Unit = { _, _, _ -> },
    ): Harness {
        val prefs = AppPreferences(InMemoryDataStore(emptyPreferences()))
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        val credentials = CredentialsStore(
            dataStore = InMemoryDataStore(emptyPreferences()),
            encrypt = { plaintext, aad -> "$aad::$plaintext" },
            decrypt = { encoded, aad ->
                if (failDecrypt) throw GeneralSecurityException("Key invalidated")
                encoded.removePrefix("$aad::")
            },
            dispatchers = dispatchers,
        )
        val coordinator = VaultSyncCoordinator(
            vaultRegistry = registry,
            credentialsStore = credentials,
            appPreferences = prefs,
            gitClient = gitClient,
            reindexPaths = onReindex,
            scope = backgroundScope,
            lockManager = lockManager,
            backgroundScheduler = backgroundScheduler,
            dispatchers = dispatchers,
            clock = fixedClock,
        )
        return Harness(prefs, registry, credentials, coordinator)
    }

    private data class Harness(
        val prefs: AppPreferences,
        val registry: VaultRegistryStore,
        val credentials: CredentialsStore,
        val coordinator: VaultSyncCoordinator,
    )

    private data class EnqueuedSessionSync(
        val vaultIds: Set<String>,
        val delaySeconds: Long,
        val syncOnMeteredNetwork: Boolean,
        val requiresNetwork: Boolean,
    )

    private class RecordingBackgroundSyncScheduler : BackgroundSyncScheduler {
        val enqueued = ArrayList<EnqueuedSessionSync>()
        var cancelCalls = 0

        override fun enqueueSessionSync(
            vaultIds: Collection<String>,
            delaySeconds: Long,
            syncOnMeteredNetwork: Boolean,
            requiresNetwork: Boolean,
        ) {
            enqueued.add(
                EnqueuedSessionSync(
                    vaultIds = vaultIds.toSet(),
                    delaySeconds = delaySeconds,
                    syncOnMeteredNetwork = syncOnMeteredNetwork,
                    requiresNetwork = requiresNetwork,
                ),
            )
        }

        override fun cancelSessionSync() {
            cancelCalls++
        }
    }

    private class FakeGitClient(
        private val onIsRepo: (File) -> Boolean = { true },
        private val onCommit: suspend (File, String, GitAuthor) -> CommitResult = { _, _, _ -> CommitResult.NothingToCommit },
        private val onFetch: suspend (File, GitCredentials) -> FetchResult = { _, _ -> FetchResult.Fetched },
        private val onPull: suspend (File, GitCredentials, GitAuthor) -> PullResult = { _, _, _ -> PullResult.UpToDate },
        private val onPush: suspend (File, GitCredentials) -> PushResult = { _, _ -> PushResult.UpToDate },
        private val onStatus: suspend (File) -> GitStatusSnapshot = {
            GitStatusSnapshot("main", GitRepoState.CLEAN, emptyList(), emptySet())
        },
        private val onMarkResolved: suspend (File, VaultPath, Boolean) -> Unit = { _, _, _ -> },
        private val onAbortMerge: suspend (File) -> Unit = {},
        private val onSetRemoteUrl: suspend (File, String?, String) -> Unit = { _, _, _ -> },
        private val onClearStaleLocks: suspend (File) -> Boolean = { false },
        private val onReleaseLock: suspend (File) -> Unit = {},
    ) : GitClient {
        override suspend fun init(repoDir: File, defaultBranch: String) = Unit
        override suspend fun clone(remoteUrl: String, targetDir: File, credentials: GitCredentials, branch: String?) = Unit
        override suspend fun isGitRepository(dir: File): Boolean = onIsRepo(dir)
        override suspend fun status(repoDir: File): GitStatusSnapshot = onStatus(repoDir)
        override suspend fun commitAllIfDirty(repoDir: File, message: String, author: GitAuthor): CommitResult =
            onCommit(repoDir, message, author)
        override suspend fun fetch(repoDir: File, credentials: GitCredentials): FetchResult =
            onFetch(repoDir, credentials)
        override suspend fun mergeFetched(repoDir: File, author: GitAuthor): PullResult =
            onPull(repoDir, GitCredentials.None, author)
        override suspend fun pull(repoDir: File, credentials: GitCredentials, author: GitAuthor): PullResult =
            onPull(repoDir, credentials, author)
        override suspend fun push(repoDir: File, credentials: GitCredentials): PushResult =
            onPush(repoDir, credentials)
        override suspend fun diffPaths(repoDir: File, fromCommit: String?, toCommit: String): Set<VaultPath> = emptySet()
        override suspend fun log(repoDir: File, limit: Int): List<GitCommit> = emptyList()
        override suspend fun markResolved(repoDir: File, path: VaultPath, deleted: Boolean) =
            onMarkResolved(repoDir, path, deleted)
        override suspend fun abortMerge(repoDir: File) = onAbortMerge(repoDir)
        override suspend fun setRemoteUrl(repoDir: File, remoteUrl: String?, defaultBranch: String) =
            onSetRemoteUrl(repoDir, remoteUrl, defaultBranch)
        override suspend fun clearStaleLocks(repoDir: File): Boolean = onClearStaleLocks(repoDir)
        override suspend fun releaseLock(repoDir: File) = onReleaseLock(repoDir)
    }
}
