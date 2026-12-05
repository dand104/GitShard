package io.gitshard.gitshard.feature.conflicts

import androidx.lifecycle.ViewModelStore
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultMutation
import io.gitshard.gitshard.core.VaultMutationKind
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.sync.VaultSyncState
import io.gitshard.gitshard.git.ConflictChoice
import io.gitshard.gitshard.git.ConflictFile
import io.gitshard.gitshard.git.ConflictKind
import io.gitshard.gitshard.git.ConflictParser
import io.gitshard.gitshard.git.SyncResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConflictsViewModelTest {

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `validates hunk choices applies resolved content and emits ResolvedAll when cleared`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val notePath = VaultPath.of("Notes/Plan.md")
        val doc = ConflictParser.parse(
            """
            # Plan
            <<<<<<< HEAD
            Local 1
            =======
            Remote 1
            >>>>>>> main
            Middle
            <<<<<<< HEAD
            Local 2
            =======
            Remote 2
            >>>>>>> main
            """.trimIndent() + "\n",
        )
        var currentFiles = listOf(ConflictFile(notePath, ConflictKind.CONTENT, doc))
        val resolvedWrites = ArrayList<Triple<VaultPath, Boolean, String?>>()

        val vm = ConflictsViewModel(
            vaultId = "v1",
            loadConflictFiles = { currentFiles },
            resolveConflictAction = { path, deleted, content ->
                resolvedWrites.add(Triple(path, deleted, content))
                currentFiles = emptyList()
                SyncResult.Synced(commitId = "c1", pulledPaths = emptySet(), pushed = true)
            },
            abortMergeAction = { SyncResult.UpToDate },
            vaultMutations = MutableSharedFlow(),
            syncStateFlow = MutableStateFlow(VaultSyncState.Conflicts(1L, setOf(notePath))),
            dispatchers = dispatchers,
        )
        val store = ViewModelStore().apply { put("c", vm) }
        val events = ArrayList<ConflictsEvent>()
        val eventJob = launch { vm.events.collect(events::add) }
        runCurrent()

        assertEquals(1, vm.uiState.value.items.size)
        assertFalse(vm.uiState.value.items[0].canApplyContent)

        vm.applyContentResolution(notePath)
        runCurrent()
        assertTrue(resolvedWrites.isEmpty())
        assertEquals(listOf(ConflictsEvent.ShowMessage("Select a resolution for every conflict section")), events)

        vm.selectAllForFile(notePath, ConflictChoice.Ours)
        vm.selectHunkChoice(notePath, hunkId = 1, choice = ConflictChoice.Theirs)
        assertTrue(vm.uiState.value.items[0].canApplyContent)

        vm.applyContentResolution(notePath)
        runCurrent()

        assertEquals(1, resolvedWrites.size)
        assertEquals(
            "# Plan\nLocal 1\nMiddle\nRemote 2\n",
            resolvedWrites.single().third,
        )
        assertTrue(events.last() is ConflictsEvent.ResolvedAll)

        eventJob.cancel()
        store.clear()
    }

    @Test
    fun `completes offline resolution when no conflicts remain and supports binary deletion and abort`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val imgPath = VaultPath.of("Assets/pic.png")
        val notePath = VaultPath.of("Note.md")
        var currentFiles = listOf(
            ConflictFile(imgPath, ConflictKind.BINARY_OR_UNPARSEABLE, isCleanText = false),
            ConflictFile(notePath, ConflictKind.DELETED_OR_MISSING),
        )
        val mutations = MutableSharedFlow<VaultMutation>(extraBufferCapacity = 8)
        var aborted = false
        var loads = 0

        val vm = ConflictsViewModel(
            vaultId = "v1",
            loadConflictFiles = {
                loads++
                currentFiles
            },
            resolveConflictAction = { path, deleted, _ ->
                currentFiles = currentFiles.filterNot { it.path == path }
                if (currentFiles.isNotEmpty()) {
                    SyncResult.Conflicts(currentFiles.mapTo(LinkedHashSet()) { it.path })
                } else {
                    SyncResult.Error("Offline", isRetryable = true)
                }
            },
            abortMergeAction = {
                aborted = true
                currentFiles = emptyList()
                SyncResult.UpToDate
            },
            vaultMutations = mutations,
            syncStateFlow = MutableStateFlow(VaultSyncState.Conflicts(1L, setOf(imgPath, notePath))),
            dispatchers = dispatchers,
        )
        val store = ViewModelStore().apply { put("c", vm) }
        val events = ArrayList<ConflictsEvent>()
        val eventJob = launch { vm.events.collect(events::add) }
        runCurrent()

        vm.resolveBinaryOrMissing(imgPath, deleted = true)
        runCurrent()
        assertEquals(listOf(notePath), vm.uiState.value.items.map { it.file.path })

        val loadsBeforeConfig = loads
        mutations.tryEmit(VaultMutation("v1", VaultMutationKind.CONFIG))
        runCurrent()
        assertEquals(loadsBeforeConfig, loads)

        vm.resolveBinaryOrMissing(notePath, deleted = true)
        runCurrent()
        assertEquals(
            ConflictsEvent.ResolvedAll("Conflicts resolved. Sync failed: Offline"),
            events.last(),
        )

        currentFiles = listOf(ConflictFile(imgPath, ConflictKind.BINARY_OR_UNPARSEABLE))
        mutations.tryEmit(VaultMutation("v1", VaultMutationKind.STRUCTURE))
        runCurrent()
        assertEquals(1, vm.uiState.value.items.size)

        vm.abortMerge()
        runCurrent()
        assertTrue(aborted)
        assertEquals(ConflictsEvent.MergeAborted, events.last())

        eventJob.cancel()
        store.clear()
    }
}
