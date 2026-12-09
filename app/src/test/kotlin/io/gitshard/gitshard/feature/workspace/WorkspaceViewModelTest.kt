package io.gitshard.gitshard.feature.workspace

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
import io.gitshard.gitshard.data.db.dao.TagCount
import io.gitshard.gitshard.data.db.dao.TaskItem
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
import io.gitshard.gitshard.git.GitCredentials
import io.gitshard.gitshard.testutil.FakeGitClient
import io.gitshard.gitshard.testutil.InMemoryDataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceViewModelTest {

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
        val store = ViewModelStore().apply { put("ws", vm) }
        runCurrent()

        val stateJob = launch { vm.headerState.collect {} }
        runCurrent()
        assertFalse(vm.headerState.value.isIndexing)
        assertEquals(WorkspaceEvent.ShowMessage("Disk read error"), vm.events.first())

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
        val store = ViewModelStore().apply { put("ws", vm) }
        val headerJob = launch { vm.headerState.collect {} }
        val filesJob = launch { vm.filesState.collect {} }

        testScheduler.runCurrent()
        assertFalse(vm.filesState.value.isInitialized)

        defaultScheduler.runCurrent()
        testScheduler.runCurrent()
        assertTrue(vm.filesState.value.isInitialized)
        assertEquals(listOf("Projects"), vm.filesState.value.folders.map { it.name })

        vm.openFolder("Projects")
        testScheduler.runCurrent()
        assertEquals("", vm.filesState.value.currentFolder)

        defaultScheduler.runCurrent()
        testScheduler.runCurrent()
        assertEquals("Projects", vm.filesState.value.currentFolder)
        assertEquals(listOf("Projects/Plan.md"), vm.filesState.value.notes.map { it.path })

        vm.selectVault("v2")
        testScheduler.runCurrent()
        assertEquals("v2", vm.headerState.value.activeVault?.id)
        assertTrue(vm.filesState.value.notes.isEmpty())
        assertTrue(vm.filesState.value.isIndexing)

        defaultScheduler.runCurrent()
        testScheduler.runCurrent()
        assertFalse(vm.filesState.value.isIndexing)
        assertEquals(listOf("Home.md"), vm.filesState.value.notes.map { it.path })

        headerJob.cancel()
        filesJob.cancel()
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
        val store = ViewModelStore().apply { put("ws", vm) }
        val stateJob = launch { vm.filesState.collect {} }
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

        val committedMessages = ArrayList<String?>()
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
        val store = ViewModelStore().apply { put("ws", vm) }
        val stateJob = launch { vm.headerState.collect {} }
        runCurrent()

        vm.syncWithMessage("   ")
        runCurrent()
        assertEquals(WorkspaceEvent.ShowMessage("Enter a commit message"), vm.events.first())

        vm.syncWithMessage("  Manual snapshot  ")
        runCurrent()
        assertEquals(listOf<String?>("Manual snapshot"), committedMessages)
        assertEquals(WorkspaceEvent.ShowMessage("Changes committed and synced"), vm.events.first())
        assertTrue(vm.headerState.value.lastSyncedAtEpochMillis != null)

        vm.clearLockAndSync()
        runCurrent()
        assertTrue(locksCleared)

        stateJob.cancel()
        store.clear()
    }

    @Test
    fun `debounces search queries clears immediately on blank and supports tag filters`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultDir = tempFolder.newFolder("vault-search")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "Notes", rootPath = vaultDir.path), setActive = true)

        val note = sampleNote("v1", "Roadmap.md")
        val executedFtsQueries = ArrayList<Pair<String, String?>>()
        val executedTagFilters = ArrayList<String?>()

        val vm = createViewModel(
            registry = registry,
            notesByVault = { MutableStateFlow(listOf(note)) },
            dispatchers = dispatchers,
            searchNotesFts = { _, q, tag ->
                executedFtsQueries.add(q to tag)
                flowOf(listOf(note))
            },
            filterNotesByTag = { _, tag ->
                executedTagFilters.add(tag)
                flowOf(listOf(note))
            },
        )
        val store = ViewModelStore().apply { put("ws", vm) }
        val searchJob = launch { vm.searchUiState.collect {} }
        runCurrent()

        vm.updateSearchQuery("r")
        advanceTimeBy(100.milliseconds)
        vm.updateSearchQuery("road")
        runCurrent()
        assertTrue(executedFtsQueries.isEmpty())

        advanceTimeBy(200.milliseconds)
        runCurrent()
        assertEquals(listOf("road*" to null), executedFtsQueries)
        assertEquals(listOf("Roadmap.md"), vm.searchUiState.value.results.map { it.path })

        // Clearing query empties results immediately without waiting for debounce.
        vm.updateSearchQuery("")
        runCurrent()
        assertTrue(vm.searchUiState.value.results.isEmpty())

        // Tag filter alone triggers filterNotesByTag without debounce.
        vm.toggleSearchTag("work")
        runCurrent()
        assertEquals(listOf<String?>("work"), executedTagFilters)
        assertEquals(listOf("Roadmap.md"), vm.searchUiState.value.results.map { it.path })

        searchJob.cancel()
        store.clear()
    }

    @Test
    fun `loads tasks and tags lazily and exposes open count toggle and tag selection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultDir = tempFolder.newFolder("vault-tabs")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "Notes", rootPath = vaultDir.path), setActive = true)

        val openTask = TaskItem(1L, "v1", "Plan.md", "Plan", 1, "Ship release", " ", false, null, "")
        val doneTask = TaskItem(2L, "v1", "Plan.md", "Plan", 2, "Write spec", "x", true, null, "")
        val taggedNote = sampleNote("v1", "Plan.md")
        var tasksObservedCount = 0
        var tagsObservedCount = 0

        val vm = createViewModel(
            registry = registry,
            notesByVault = { MutableStateFlow(listOf(taggedNote)) },
            dispatchers = dispatchers,
            observeTasks = { _, includeCompleted ->
                tasksObservedCount++
                flowOf(if (includeCompleted) listOf(openTask, doneTask) else listOf(openTask))
            },
            observeOpenTaskCount = { flowOf(1) },
            observeTagCounts = {
                tagsObservedCount++
                flowOf(listOf(TagCount("work", 1)))
            },
            observeNotesByTag = { _, _ -> flowOf(listOf(taggedNote)) },
        )
        val store = ViewModelStore().apply { put("ws", vm) }
        val headerJob = launch { vm.headerState.collect {} }
        runCurrent()

        // Tasks and Tags streams stay unsubscribed while only header/files are collected.
        assertEquals(1, vm.headerState.value.openTaskCount)
        assertEquals(0, tasksObservedCount)
        assertEquals(0, tagsObservedCount)

        val tasksJob = launch { vm.tasksState.collect {} }
        runCurrent()
        assertEquals(listOf(openTask), vm.tasksState.value.tasks)
        vm.setShowCompletedTasks(true)
        runCurrent()
        assertEquals(listOf(openTask, doneTask), vm.tasksState.value.tasks)
        assertEquals(1, vm.tasksState.value.openCount)

        val tagsJob = launch { vm.tagsState.collect {} }
        runCurrent()
        assertEquals(listOf(TagCount("work", 1)), vm.tagsState.value.tags)
        vm.selectTag("work")
        runCurrent()
        assertEquals("work", vm.headerState.value.selectedTag)
        assertEquals(listOf("Plan.md"), vm.tagsState.value.notesForSelectedTag.map { it.path })

        headerJob.cancel()
        tasksJob.cancel()
        tagsJob.cancel()
        store.clear()
    }

    @Test
    fun `archives restores and excludes archived bookmarks from favorites`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultDir = tempFolder.newFolder("vault-archive-pull")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "Notes", rootPath = vaultDir.path), setActive = true)
        File(vaultDir, "Plan.md").writeText("# Plan\n")

        val note = sampleNote("v1", "Plan.md")
        val vm = createViewModel(
            registry = registry,
            notesByVault = { MutableStateFlow(listOf(note)) },
            dispatchers = dispatchers,
            readBookmarkedPaths = { setOf("Plan.md", "Archive/Old.md") },
        )
        val store = ViewModelStore().apply { put("ws", vm) }
        val headerJob = launch { vm.headerState.collect {} }
        val filesJob = launch { vm.filesState.collect {} }
        runCurrent()

        assertEquals(listOf("Plan.md"), vm.filesState.value.favoriteNotes.map { it.path })

        vm.archiveNote(note)
        runCurrent()
        val archivedEvent = vm.events.first() as WorkspaceEvent.NoteArchived
        assertEquals(VaultPath.of("Archive/Plan.md"), archivedEvent.archivedPath)

        vm.restoreNote("v1", archivedEvent.archivedPath)
        runCurrent()
        assertTrue(File(vaultDir, "Plan.md").exists())

        headerJob.cancel()
        filesJob.cancel()
        store.clear()
    }

    @Test
    fun `pullToSync runs sync ignores duplicate triggers while in flight and updates lastSyncedAt`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultDir = tempFolder.newFolder("vault-pull-sync")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "Notes", rootPath = vaultDir.path), setActive = true)

        val fetchEntered = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        var fetchCalls = 0
        val vm = createViewModel(
            registry = registry,
            notesByVault = { MutableStateFlow(emptyList()) },
            dispatchers = dispatchers,
            onFetch = { _, _ ->
                fetchCalls++
                fetchEntered.complete(Unit)
                releaseFetch.await()
                FetchResult.NoRemote
            },
        )
        val store = ViewModelStore().apply { put("ws", vm) }
        val headerJob = launch { vm.headerState.collect {} }
        runCurrent()

        vm.pullToSync()
        runCurrent()
        fetchEntered.await()
        assertTrue(vm.headerState.value.isPullRefreshing)

        vm.pullToSync()
        runCurrent()
        assertEquals(1, fetchCalls)

        releaseFetch.complete(Unit)
        runCurrent()
        assertFalse(vm.headerState.value.isPullRefreshing)
        assertEquals(1, fetchCalls)
        assertTrue(vm.headerState.value.lastSyncedAtEpochMillis != null)

        headerJob.cancel()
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
        readBookmarkedPaths: suspend (File) -> Set<String> = { emptySet() },
        vaultMutations: Flow<VaultMutation> = emptyFlow(),
        searchNotesFts: (String, String, String?) -> Flow<List<NoteEntity>> = { _, _, _ -> flowOf(emptyList()) },
        filterNotesByTag: (String, String?) -> Flow<List<NoteEntity>> = { _, _ -> flowOf(emptyList()) },
        observeTasks: (String, Boolean) -> Flow<List<TaskItem>> = { _, _ -> flowOf(emptyList()) },
        observeOpenTaskCount: (String) -> Flow<Int> = { flowOf(0) },
        observeTagCounts: (String) -> Flow<List<TagCount>> = { flowOf(emptyList()) },
        observeNotesByTag: (String, String) -> Flow<List<NoteEntity>> = { _, _ -> flowOf(emptyList()) },
        syncVaultIndex: suspend (String, File) -> Unit = { _, _ -> },
        onCommit: suspend (File, String?, GitAuthor) -> CommitResult = { _, _, _ -> CommitResult.NothingToCommit },
        onFetch: suspend (File, GitCredentials) -> FetchResult = { _, _ -> FetchResult.Fetched },
        onClearStaleLocks: suspend (File) -> Boolean = { false },
    ): WorkspaceViewModel {
        val prefs = AppPreferences(InMemoryDataStore(emptyPreferences()))
        val credentials = CredentialsStore(
            dataStore = InMemoryDataStore(emptyPreferences()),
            encrypt = { p, _ -> p },
            decrypt = { e, _ -> e },
            dispatchers = dispatchers,
        )
        val fakeGit = FakeGitClient(
            onCommit = onCommit,
            onFetch = onFetch,
            onClearStaleLocks = onClearStaleLocks,
        )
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
        val dataSource = object : WorkspaceDataSource {
            override fun observeNotesInFolder(vaultId: String, folderPath: String): Flow<List<NoteEntity>> =
                notesByVault(vaultId).map { notes ->
                    notes.filter { it.folderPath == folderPath }
                        .sortedWith(
                            compareByDescending<NoteEntity> { it.lastModified }
                                .thenBy { it.title.lowercase() },
                        )
                }

            override fun observeFolderNoteCounts(vaultId: String): Flow<List<FolderNoteCount>> =
                notesByVault(vaultId).map { notes ->
                    notes.groupingBy { it.folderPath }.eachCount()
                        .map { (folderPath, count) -> FolderNoteCount(folderPath, count) }
                }

            override fun observeNotesByPaths(vaultId: String, paths: List<String>): Flow<List<NoteEntity>> {
                val wanted = paths.toSet()
                return notesByVault(vaultId).map { notes -> notes.filter { it.path in wanted } }
            }

            override fun searchNotesFts(vaultId: String, ftsQuery: String, tag: String?) = searchNotesFts(vaultId, ftsQuery, tag)
            override fun filterNotesByTag(vaultId: String, tag: String?) = filterNotesByTag(vaultId, tag)
            override fun observeTasks(vaultId: String, includeCompleted: Boolean) = observeTasks(vaultId, includeCompleted)
            override fun observeOpenTaskCount(vaultId: String) = observeOpenTaskCount(vaultId)
            override fun observeTagCounts(vaultId: String) = observeTagCounts(vaultId)
            override fun observeNotesByTag(vaultId: String, tag: String) = observeNotesByTag(vaultId, tag)
            override suspend fun listDirectEntries(vaultRoot: File, folderPath: String) = listDirectEntries(vaultRoot, folderPath)
            override suspend fun readShowUnsupportedFiles(vaultRoot: File) = false
            override suspend fun readBookmarkedPaths(vaultRoot: File) = readBookmarkedPaths(vaultRoot)
            override val vaultMutations: Flow<VaultMutation> = vaultMutations
            override suspend fun syncVaultIndex(vaultId: String, vaultRoot: File) = syncVaultIndex(vaultId, vaultRoot)
        }
        return WorkspaceViewModel(
            vaultRegistry = registry,
            dataSource = dataSource,
            noteService = noteService,
            syncCoordinator = coordinator,
            dispatchers = dispatchers,
        )
    }
}
