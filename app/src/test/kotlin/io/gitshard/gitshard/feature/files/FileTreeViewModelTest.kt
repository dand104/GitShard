package io.gitshard.gitshard.feature.files

import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultMutation
import io.gitshard.gitshard.core.VaultMutationKind
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.NoteService
import io.gitshard.gitshard.data.VaultDirectEntries
import io.gitshard.gitshard.data.VaultStorage
import io.gitshard.gitshard.data.db.dao.FolderNoteCount
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.CredentialsStore
import io.gitshard.gitshard.data.prefs.NoteConfigStore
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryState
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.data.sync.VaultSyncCoordinator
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
import io.gitshard.gitshard.testutil.InMemoryDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class FileTreeViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `buffers reindexActiveVault failure emitted before UI subscribes without crashing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultDir = tempFolder.newFolder("vault-err")

        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "Notes", rootPath = vaultDir.path), setActive = true)

        val vm = createViewModel(
            registry = registry,
            notesByVault = { MutableStateFlow(emptyList()) },
            dispatchers = dispatchers,
            syncVaultIndex = { _, _ -> throw IOException("Disk read error") },
        )
        val store = ViewModelStore().apply { put("ft", vm) }
        runCurrent()

        val stateJob = launch { vm.uiState.collect {} }
        runCurrent()
        assertFalse(vm.uiState.value.isIndexing)
        assertEquals(FileTreeEvent.ShowMessage("Disk read error"), vm.events.first())

        stateJob.cancel()
        store.clear()
    }

    @Test
    fun `computes folder listing on default dispatcher and never flashes stale notes on vault switch`() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val defaultScheduler = TestCoroutineScheduler()
        val defaultDispatcher = StandardTestDispatcher(defaultScheduler)
        Dispatchers.setMain(mainDispatcher)
        val dispatchers = AppDispatchers(io = mainDispatcher, default = defaultDispatcher, main = mainDispatcher)

        val dir1 = tempFolder.newFolder("vault-1")
        val dir2 = tempFolder.newFolder("vault-2")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "One", rootPath = dir1.path), setActive = true)
        registry.upsert(VaultConfig(id = "v2", name = "Two", rootPath = dir2.path))

        val notesV1 = MutableStateFlow(listOf(sampleNote("v1", "Projects/Plan.md")))
        val notesV2 = MutableStateFlow(listOf(sampleNote("v2", "Home.md")))

        val vm = createViewModel(
            registry = registry,
            notesByVault = { id -> if (id == "v1") notesV1 else notesV2 },
            dispatchers = dispatchers,
        )
        val store = ViewModelStore().apply { put("ft", vm) }
        val stateJob = launch { vm.uiState.collect {} }

        testScheduler.runCurrent()
        assertFalse(vm.uiState.value.isInitialized)

        defaultScheduler.runCurrent()
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.isInitialized)
        assertEquals(listOf("Projects"), vm.uiState.value.folders.map { it.name })

        vm.openFolder("Projects")
        testScheduler.runCurrent()
        assertEquals("", vm.uiState.value.currentFolder)

        defaultScheduler.runCurrent()
        testScheduler.runCurrent()
        assertEquals("Projects", vm.uiState.value.currentFolder)
        assertEquals(listOf("Projects/Plan.md"), vm.uiState.value.notes.map { it.path })

        vm.selectVault("v2")
        testScheduler.runCurrent()
        assertEquals("v2", vm.uiState.value.activeVault?.id)
        assertTrue(vm.uiState.value.notes.isEmpty())
        assertTrue(vm.uiState.value.isIndexing)

        defaultScheduler.runCurrent()
        testScheduler.runCurrent()
        assertFalse(vm.uiState.value.isIndexing)
        assertEquals(listOf("Home.md"), vm.uiState.value.notes.map { it.path })

        stateJob.cancel()
        store.clear()
        defaultScheduler.runCurrent()
    }

    @Test
    fun `ignores content-only mutations for disk refresh while reacting to structure and config changes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultDir = tempFolder.newFolder("vault-mutations")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "One", rootPath = vaultDir.path), setActive = true)

        val mutations = MutableSharedFlow<VaultMutation>(extraBufferCapacity = 8)
        var diskReads = 0

        val vm = createViewModel(
            registry = registry,
            notesByVault = { MutableStateFlow(emptyList()) },
            dispatchers = dispatchers,
            listDirectEntries = { _, _ ->
                diskReads++
                VaultDirectEntries()
            },
            vaultMutations = mutations,
        )
        val store = ViewModelStore().apply { put("ft", vm) }
        val stateJob = launch { vm.uiState.collect {} }
        runCurrent()
        val initialReads = diskReads

        mutations.tryEmit(VaultMutation("v1", VaultMutationKind.CONTENT))
        runCurrent()
        assertEquals(initialReads, diskReads)

        mutations.tryEmit(VaultMutation("v1", VaultMutationKind.STRUCTURE))
        runCurrent()
        assertEquals(initialReads + 1, diskReads)

        mutations.tryEmit(VaultMutation("v1", VaultMutationKind.CONFIG))
        runCurrent()
        assertEquals(initialReads + 2, diskReads)

        stateJob.cancel()
        store.clear()
    }

    @Test
    fun `syncWithMessage validates message commits and clearLockAndSync updates lastSyncedAt`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultDir = tempFolder.newFolder("vault-sync-actions")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "One", rootPath = vaultDir.path), setActive = true)

        val committedMessages = ArrayList<String>()
        var locksCleared = false

        val vm = createViewModel(
            registry = registry,
            notesByVault = { MutableStateFlow(emptyList()) },
            dispatchers = dispatchers,
            onCommit = { _, message, _ ->
                committedMessages.add(message)
                CommitResult.Committed("abc123", changedCount = 1)
            },
            onFetch = { _, _ -> FetchResult.NoRemote },
            onClearStaleLocks = {
                locksCleared = true
                true
            },
        )
        val store = ViewModelStore().apply { put("ft", vm) }
        val stateJob = launch { vm.uiState.collect {} }
        runCurrent()

        vm.syncWithMessage("   ")
        runCurrent()
        assertEquals(FileTreeEvent.ShowMessage("Enter a commit message"), vm.events.first())

        vm.syncWithMessage("  Manual snapshot  ")
        runCurrent()
        assertEquals(listOf("Manual snapshot"), committedMessages)
        assertEquals(FileTreeEvent.ShowMessage("Changes committed and synced"), vm.events.first())
        assertTrue(vm.uiState.value.lastSyncedAtEpochMillis != null)

        vm.clearLockAndSync()
        runCurrent()
        assertTrue(locksCleared)

        stateJob.cancel()
        store.clear()
    }

    private fun sampleNote(vaultId: String, path: String) = NoteEntity(
        vaultId = vaultId,
        path = path,
        folderPath = path.substringBeforeLast('/', missingDelimiterValue = ""),
        name = path.substringAfterLast('/'),
        title = path.substringAfterLast('/').removeSuffix(".md"),
        snippet = "",
        lastModified = 100L,
        fileSize = 10L,
        wordCount = 1,
    )

    private fun TestScope.createViewModel(
        registry: VaultRegistryStore,
        notesByVault: (String) -> Flow<List<NoteEntity>>,
        dispatchers: AppDispatchers,
        listDirectEntries: suspend (File, String) -> VaultDirectEntries = { _, _ -> VaultDirectEntries() },
        vaultMutations: Flow<VaultMutation> = emptyFlow(),
        syncVaultIndex: suspend (String, File) -> Unit = { _, _ -> },
        onCommit: suspend (File, String, GitAuthor) -> CommitResult = { _, _, _ -> CommitResult.NothingToCommit },
        onFetch: suspend (File, GitCredentials) -> FetchResult = { _, _ -> FetchResult.Fetched },
        onClearStaleLocks: suspend (File) -> Boolean = { false },
    ): FileTreeViewModel {
        val prefs = AppPreferences(InMemoryDataStore(emptyPreferences()))
        val credentials = CredentialsStore(
            dataStore = InMemoryDataStore(emptyPreferences()),
            encrypt = { p, _ -> p },
            decrypt = { e, _ -> e },
            dispatchers = dispatchers,
        )
        val fakeGit = object : GitClient {
            override suspend fun init(repoDir: File, defaultBranch: String) = Unit
            override suspend fun clone(
                remoteUrl: String,
                targetDir: File,
                credentials: GitCredentials,
                branch: String?,
            ) = Unit

            override suspend fun isGitRepository(dir: File): Boolean = true
            override suspend fun status(repoDir: File) =
                GitStatusSnapshot("main", GitRepoState.CLEAN, emptyList(), emptySet())

            override suspend fun commitAllIfDirty(
                repoDir: File,
                message: String,
                author: GitAuthor,
            ) = onCommit(repoDir, message, author)

            override suspend fun fetch(repoDir: File, credentials: GitCredentials) = onFetch(repoDir, credentials)
            override suspend fun mergeFetched(repoDir: File, author: GitAuthor) = PullResult.UpToDate
            override suspend fun pull(
                repoDir: File,
                credentials: GitCredentials,
                author: GitAuthor,
            ) = PullResult.UpToDate

            override suspend fun push(repoDir: File, credentials: GitCredentials) = PushResult.UpToDate
            override suspend fun diffPaths(
                repoDir: File,
                fromCommit: String?,
                toCommit: String,
            ) = emptySet<VaultPath>()

            override suspend fun log(repoDir: File, limit: Int) = emptyList<GitCommit>()
            override suspend fun markResolved(repoDir: File, path: VaultPath, deleted: Boolean) = Unit
            override suspend fun abortMerge(repoDir: File) = Unit
            override suspend fun setRemoteUrl(repoDir: File, remoteUrl: String?, defaultBranch: String) = Unit
            override suspend fun clearStaleLocks(repoDir: File) = onClearStaleLocks(repoDir)
            override suspend fun releaseLock(repoDir: File) = Unit
        }
        val coordinator = VaultSyncCoordinator(
            vaultRegistry = registry,
            credentialsStore = credentials,
            appPreferences = prefs,
            gitClient = fakeGit,
            reindexPaths = { _, _, _ -> },
            scope = backgroundScope,
            dispatchers = dispatchers,
        )
        val noteService = NoteService(
            vaultRegistry = registry,
            storage = VaultStorage(dispatchers),
            indexSingleFile = { _, _, _, _ -> },
            reindexPaths = { _, _, _ -> },
            config = NoteConfigStore(dispatchers = dispatchers),
        )
        return FileTreeViewModel(
            vaultRegistry = registry,
            observeNotesInFolder = { vaultId, folderPath ->
                notesByVault(vaultId).map { notes ->
                    notes.filter { it.folderPath == folderPath }
                        .sortedWith(
                            compareByDescending<NoteEntity> { it.lastModified }
                                .thenBy { it.title.lowercase() },
                        )
                }
            },
            observeFolderNoteCounts = { vaultId ->
                notesByVault(vaultId).map { notes ->
                    notes.groupingBy { it.folderPath }.eachCount()
                        .map { (folderPath, count) -> FolderNoteCount(folderPath, count) }
                }
            },
            listDirectEntries = listDirectEntries,
            readShowUnsupportedFiles = { false },
            vaultMutations = vaultMutations,
            syncVaultIndex = syncVaultIndex,
            noteService = noteService,
            syncCoordinator = coordinator,
            dispatchers = dispatchers,
        )
    }
}
