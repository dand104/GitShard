package io.gitshard.gitshard.feature.editor

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.SaveNoteResult
import io.gitshard.gitshard.data.VaultFileEntry
import io.gitshard.gitshard.data.db.dao.BacklinkItem
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.sync.VaultExternalChange
import io.gitshard.gitshard.git.SyncResult
import io.gitshard.gitshard.testutil.InMemoryDataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class EditorViewModelTest {

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `debounces edits clears dirty when reverted handles errors and flushes latest without stale overwrite`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val prefs = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences()))
        val gateway = FakeNoteGateway(diskContent = "Initial")

        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Notes/Plan.md"),
            gateway = gateway,
            appPreferences = prefs,
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )

        runCurrent()
        assertFalse(vm.uiState.value.isLoading)
        assertEquals("Initial", vm.textFieldState.text.toString())
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)

        vm.textFieldState.edit { append("!") }
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(EditorSaveState.DIRTY, vm.uiState.value.saveState)

        vm.textFieldState.edit { replace(length - 1, length, "") }
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)
        advanceTimeBy(1_000L.milliseconds)
        runCurrent()
        assertEquals(emptyList<String>(), gateway.saved)

        gateway.failNextSave = true
        vm.textFieldState.edit { append(" v2") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(800L.milliseconds)
        runCurrent()
        assertEquals(EditorSaveState.ERROR, vm.uiState.value.saveState)

        gateway.failNextSave = false
        vm.retrySave()
        runCurrent()
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)
        assertEquals(listOf("Initial v2"), gateway.saved)

        val gate = CompletableDeferred<Unit>()
        gateway.saveGate = gate
        vm.textFieldState.edit { append(" +A") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(800L.milliseconds)
        runCurrent()
        assertEquals(EditorSaveState.SAVING, vm.uiState.value.saveState)

        vm.textFieldState.edit { append(" +B") }
        Snapshot.sendApplyNotifications()
        vm.flushSave()
        gate.complete(Unit)
        runCurrent()

        assertEquals("Initial v2 +A +B", gateway.saved.last())
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)
    }

    @Test
    fun `exposes load error when note cannot be read`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val gateway = FakeNoteGateway(readError = IOException("File not found"))

        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Missing.md"),
            gateway = gateway,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )

        runCurrent()
        assertFalse(vm.uiState.value.isLoading)
        assertEquals("File not found", vm.uiState.value.loadError)
    }

    @Test
    fun `auto-reloads clean editor preserves selection ignores unrelated events and queues pre-load sync`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val loadGate = CompletableDeferred<Unit>()
        val gateway = FakeNoteGateway(diskContent = "Initial text", readGate = loadGate)
        val externalChanges = MutableSharedFlow<VaultExternalChange>(extraBufferCapacity = 8)
        val path = VaultPath.of("Notes/Plan.md")

        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = path,
            gateway = gateway,
            externalChanges = externalChanges,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )
        val events = ArrayList<EditorEvent>()
        val eventJob = launch { vm.events.collect(events::add) }
        runCurrent()

        gateway.diskContent = "Pulled during load"
        externalChanges.tryEmit(VaultExternalChange("v1", setOf(path)))
        runCurrent()

        loadGate.complete(Unit)
        runCurrent()
        assertEquals("Pulled during load", vm.textFieldState.text.toString())
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)
        assertEquals(listOf(EditorEvent.ReloadedFromSync), events)

        vm.textFieldState.edit { selection = TextRange(6) }
        gateway.diskContent = "Short"
        externalChanges.tryEmit(VaultExternalChange("other-vault", setOf(path)))
        externalChanges.tryEmit(VaultExternalChange("v1", setOf(VaultPath.of("Other.md"))))
        runCurrent()
        assertEquals("Pulled during load", vm.textFieldState.text.toString())

        externalChanges.tryEmit(VaultExternalChange("v1", setOf(path)))
        runCurrent()
        assertEquals("Short", vm.textFieldState.text.toString())
        assertEquals(TextRange(5), vm.textFieldState.selection)
        assertNull(vm.uiState.value.externalChange)
        eventJob.cancel()
    }

    @Test
    fun `pauses autosave on dirty conflict supports reload overwrite and handles deleted-before-reload`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val path = VaultPath.of("Notes/Plan.md")
        val gateway = FakeNoteGateway(diskContent = "Base")
        val externalChanges = MutableSharedFlow<VaultExternalChange>(extraBufferCapacity = 8)

        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = path,
            gateway = gateway,
            externalChanges = externalChanges,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )
        runCurrent()

        vm.textFieldState.edit { append(" + local") }
        Snapshot.sendApplyNotifications()
        runCurrent()

        val conflictedDisk = "<<<<<<< HEAD\nBase\n=======\nRemote\n>>>>>>> main\n"
        gateway.diskContent = conflictedDisk
        externalChanges.tryEmit(VaultExternalChange("v1", setOf(path), isConflict = true))
        runCurrent()

        val conflict = vm.uiState.value.externalChange as ExternalFileChange.ModifiedOnDisk
        assertEquals(conflictedDisk, conflict.diskContent)
        assertTrue(conflict.hasGitConflictMarkers)

        advanceTimeBy(1_000L.milliseconds)
        vm.flushSave()
        runCurrent()
        assertEquals(conflictedDisk, gateway.diskContent)

        gateway.diskContent = null
        vm.resolveUseDiskVersion()
        runCurrent()
        assertEquals(ExternalFileChange.DeletedOnDisk, vm.uiState.value.externalChange)

        gateway.diskContent = "Fresh remote"
        vm.resolveUseDiskVersion()
        runCurrent()
        assertEquals("Fresh remote", vm.textFieldState.text.toString())
        assertNull(vm.uiState.value.externalChange)
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)

        vm.textFieldState.edit { append(" + mine") }
        Snapshot.sendApplyNotifications()
        runCurrent()
        gateway.diskContent = "Remote v4"
        externalChanges.tryEmit(VaultExternalChange("v1", setOf(path)))
        runCurrent()
        assertTrue(vm.uiState.value.externalChange is ExternalFileChange.ModifiedOnDisk)

        vm.resolveKeepLocalVersion()
        runCurrent()
        assertEquals("Fresh remote + mine", gateway.diskContent)
        assertNull(vm.uiState.value.externalChange)
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)
    }

    @Test
    fun `catches silent disk modification via CAS without external change event`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val gateway = FakeNoteGateway(diskContent = "Initial")
        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Notes/Plan.md"),
            gateway = gateway,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )
        runCurrent()

        gateway.diskContent = "External silent update"
        vm.textFieldState.edit { append(" + unsaved") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(800L.milliseconds)
        runCurrent()

        assertEquals("External silent update", gateway.diskContent)
        val conflict = vm.uiState.value.externalChange as ExternalFileChange.ModifiedOnDisk
        assertEquals("External silent update", conflict.diskContent)
        assertFalse(conflict.hasGitConflictMarkers)
    }

    @Test
    fun `onCleared writes single conflict copy when in-flight save conflicts and discard skips saving`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val path = VaultPath.of("Notes/Plan.md")
        val gateway = FakeNoteGateway(diskContent = "Base")
        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = path,
            gateway = gateway,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )
        val store = ViewModelStore().apply { put("editor", vm) }
        runCurrent()

        val gate = CompletableDeferred<Unit>()
        gateway.saveGate = gate
        vm.textFieldState.edit { append(" + A") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(800L.milliseconds)
        runCurrent()

        gateway.diskContent = "Remote winner"
        vm.textFieldState.edit { append(" + B") }
        Snapshot.sendApplyNotifications()
        store.clear()
        gate.complete(Unit)
        runCurrent()

        assertEquals("Remote winner", gateway.diskContent)
        assertEquals(listOf("Base + A + B"), gateway.conflictCopies)

        val discardedGateway = FakeNoteGateway(diskContent = "Base")
        val discardedVm = EditorViewModel(
            vaultId = "v1",
            notePath = path,
            gateway = discardedGateway,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )
        val discardedStore = ViewModelStore().apply { put("editor", discardedVm) }
        runCurrent()

        discardedGateway.diskContent = null
        discardedVm.textFieldState.edit { append(" + throwaway") }
        Snapshot.sendApplyNotifications()
        discardedVm.discardAndClose()
        discardedStore.clear()
        runCurrent()

        assertNull(discardedGateway.diskContent)
        assertTrue(discardedGateway.conflictCopies.isEmpty())
    }

    @Test
    fun `syncNow flushes unsaved edits before syncing and refuses sync during unresolved conflict`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val path = VaultPath.of("Notes/Plan.md")
        val gateway = FakeNoteGateway(diskContent = "Initial")
        var diskAtSyncTime: String? = null
        var syncCalls = 0

        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = path,
            gateway = gateway,
            syncVaultAction = {
                syncCalls++
                diskAtSyncTime = gateway.diskContent
                SyncResult.Synced(commitId = "c1", pulledPaths = emptySet(), pushed = true)
            },
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )
        val events = ArrayList<EditorEvent>()
        val eventJob = launch { vm.events.collect(events::add) }
        runCurrent()

        vm.textFieldState.edit { append(" + instant") }
        Snapshot.sendApplyNotifications()
        vm.syncNow()
        runCurrent()

        assertEquals(1, syncCalls)
        assertEquals("Initial + instant", diskAtSyncTime)
        assertEquals(listOf(EditorEvent.ShowMessage("Synced")), events)

        gateway.diskContent = "Remote change"
        vm.textFieldState.edit { append(" + conflict") }
        Snapshot.sendApplyNotifications()
        vm.syncNow()
        runCurrent()

        assertEquals(1, syncCalls)
        assertTrue(vm.uiState.value.externalChange is ExternalFileChange.ModifiedOnDisk)
        eventJob.cancel()
    }

    @Test
    fun `renames note inline from title field and deletes untouched empty draft on close`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val renamedGateway = FakeNoteGateway(diskContent = "")
        val renamedVm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Inbox/Untitled.md"),
            gateway = renamedGateway,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
            isNewNote = true,
        )
        runCurrent()
        assertEquals("", renamedVm.titleFieldState.text.toString())

        renamedVm.titleFieldState.edit { append("Roadmap") }
        renamedVm.commitTitleRename()
        runCurrent()
        assertEquals(VaultPath.of("Inbox/Roadmap.md"), renamedVm.uiState.value.notePath)

        val emptyDraftGateway = FakeNoteGateway(diskContent = "")
        val emptyDraftVm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Untitled.md"),
            gateway = emptyDraftGateway,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
            isNewNote = true,
        )
        val store = ViewModelStore().apply { put("draft", emptyDraftVm) }
        runCurrent()
        store.clear()
        runCurrent()
        assertEquals(listOf(VaultPath.of("Untitled.md")), emptyDraftGateway.deleted)
    }

    @Test
    fun `suggests wikilinks lazily with debounce excludes self disambiguates duplicates and clears immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val selfNote = sampleEntity("Notes/Home.md")
        val dupWork = sampleEntity("Work/Index.md")
        val dupPersonal = sampleEntity("Personal/Index.md")
        var suggestSubscriptions = 0

        val gateway = FakeNoteGateway(
            diskContent = "Start ",
            catalog = listOf(selfNote, dupWork, dupPersonal),
            onSuggestSubscribe = { suggestSubscriptions++ },
        )

        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Notes/Home.md"),
            gateway = gateway,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )
        runCurrent()
        assertEquals(0, suggestSubscriptions)

        val job = launch { vm.wikilinkSuggestions.collect {} }
        runCurrent()

        vm.textFieldState.edit { append("[[") }
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(listOf("Work/Index.md", "Personal/Index.md"), vm.wikilinkSuggestions.value.map { it.path })
        assertEquals(1, suggestSubscriptions)

        vm.textFieldState.edit { append("Ind") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(100.milliseconds)
        runCurrent()
        assertEquals(1, suggestSubscriptions)

        advanceTimeBy(100.milliseconds)
        runCurrent()
        assertEquals(2, suggestSubscriptions)

        vm.insertWikilinkSuggestion(dupWork)
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals("Start [[Work/Index]]", vm.textFieldState.text.toString())
        assertTrue(vm.wikilinkSuggestions.value.isEmpty())

        job.cancel()
    }

    @Test
    fun `toggles tasks in preview and resolves existing self-heading and unresolved wikilinks`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val gateway = FakeNoteGateway(
            diskContent = "- [ ] Ship preview\n",
            catalog = listOf(sampleEntity("Docs/Guide.md")),
        )
        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Home.md"),
            gateway = gateway,
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
            dispatchers = dispatchers,
        )
        val events = ArrayList<EditorEvent>()
        val eventJob = launch { vm.events.collect(events::add) }
        runCurrent()

        vm.toggleTaskInPreview(1)
        Snapshot.sendApplyNotifications()
        assertEquals("- [x] Ship preview\n", vm.textFieldState.text.toString())

        vm.openWikilink("#Goals")
        runCurrent()
        assertEquals(EditorEvent.ScrollToHeading("Goals"), events.last())

        vm.openWikilink("Guide")
        runCurrent()
        assertEquals(EditorEvent.OpenNote("v1", "Docs/Guide.md"), events.last())
        assertEquals("- [x] Ship preview\n", gateway.diskContent)

        vm.openWikilink("Ideas/Fresh")
        runCurrent()
        assertEquals(listOf(VaultPath.of("Ideas/Fresh.md")), gateway.created)
        assertEquals(EditorEvent.OpenNote("v1", "Ideas/Fresh.md"), events.last())

        vm.openWikilink("Assets/diagram.png")
        runCurrent()
        assertEquals(EditorEvent.ShowMessage("Preview for diagram.png is not supported yet"), events.last())

        eventJob.cancel()
    }

    private fun sampleEntity(path: String) = NoteEntity(
        vaultId = "v1",
        path = path,
        folderPath = path.substringBeforeLast('/', ""),
        name = path.substringAfterLast('/'),
        title = path.substringAfterLast('/').removeSuffix(".md"),
        snippet = "",
        lastModified = 100L,
        fileSize = 10L,
        wordCount = 1,
    )

    private class FakeNoteGateway(
        var diskContent: String? = null,
        private val readError: Throwable? = null,
        var readGate: CompletableDeferred<Unit>? = null,
        var saveGate: CompletableDeferred<Unit>? = null,
        var failNextSave: Boolean = false,
        private val catalog: List<NoteEntity> = emptyList(),
        private val onSuggestSubscribe: () -> Unit = {},
        private val backlinksFlow: (String) -> Flow<List<BacklinkItem>> = { flowOf(emptyList()) },
    ) : EditorNoteGateway {
        val saved = ArrayList<String>()
        val conflictCopies = ArrayList<String>()
        val deleted = ArrayList<VaultPath>()
        val created = ArrayList<VaultPath>()

        override suspend fun readNote(vaultId: String, path: VaultPath): String {
            readError?.let { throw it }
            val initial = requireNotNull(diskContent)
            readGate?.let { gate ->
                readGate = null
                gate.await()
            }
            return initial
        }

        override suspend fun readNoteOrNull(vaultId: String, path: VaultPath): String? = diskContent

        override suspend fun saveNoteGuarded(
            vaultId: String,
            path: VaultPath,
            content: String,
            expectedBaseContent: String?,
        ): SaveNoteResult {
            saveGate?.let { gate ->
                saveGate = null
                gate.await()
            }
            if (failNextSave) throw IOException("Disk full")
            val current = diskContent
            if (expectedBaseContent != null) {
                if (current == null) return SaveNoteResult.DeletedExternally
                if (current != expectedBaseContent) return SaveNoteResult.Conflict(current)
            }
            diskContent = content
            saved.add(content)
            return SaveNoteResult.Saved(VaultFileEntry(path, 1L, content.length.toLong()))
        }

        override suspend fun saveConflictCopy(
            vaultId: String,
            originalPath: VaultPath,
            content: String,
        ): VaultPath {
            conflictCopies.add(content)
            return VaultPath.of("${originalPath.nameWithoutExtension} (conflict).md")
        }

        override suspend fun renameNoteByTitle(vaultId: String, from: VaultPath, newTitle: String): VaultPath {
            val cleaned = newTitle.trim()
            return from.parent?.resolve("$cleaned.md") ?: VaultPath.of("$cleaned.md")
        }

        override suspend fun deleteNote(vaultId: String, path: VaultPath): Boolean {
            deleted.add(path)
            diskContent = null
            return true
        }

        override suspend fun createNote(vaultId: String, title: String, folder: VaultPath?): VaultPath {
            val path = folder?.resolve("$title.md") ?: VaultPath.of("$title.md")
            created.add(path)
            return path
        }

        override fun suggestNotes(vaultId: String, query: String, limit: Int): Flow<List<NoteEntity>> {
            onSuggestSubscribe()
            val q = query.lowercase()
            return flowOf(
                catalog.filter {
                    q.isEmpty() || it.title.lowercase().contains(q) || it.path.lowercase().contains(q)
                }.take(limit),
            )
        }

        override fun observeBacklinks(vaultId: String, targetPath: String): Flow<List<BacklinkItem>> =
            backlinksFlow(targetPath)

        override suspend fun getAllNotePaths(vaultId: String): List<String> =
            catalog.map { it.path }
    }
}
