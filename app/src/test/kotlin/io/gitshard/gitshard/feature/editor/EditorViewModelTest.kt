package io.gitshard.gitshard.feature.editor

import androidx.compose.runtime.snapshots.Snapshot
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.testutil.InMemoryDataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

        val prefs = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences()))
        val saved = ArrayList<String>()
        var failNextSave = false
        var blockFirstSave: CompletableDeferred<Unit>? = null

        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Notes/Plan.md"),
            readNote = { _, _ -> "Initial" },
            saveNote = { _, _, content ->
                blockFirstSave?.let { gate ->
                    blockFirstSave = null
                    gate.await()
                }
                if (failNextSave) throw IOException("Disk full")
                saved.add(content)
            },
            appPreferences = prefs,
            appScope = backgroundScope,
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
        assertEquals(emptyList<String>(), saved)

        failNextSave = true
        vm.textFieldState.edit { append(" v2") }
        Snapshot.sendApplyNotifications()
        advanceTimeBy(800L.milliseconds)
        runCurrent()
        assertEquals(EditorSaveState.ERROR, vm.uiState.value.saveState)

        failNextSave = false
        vm.retrySave()
        runCurrent()
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)
        assertEquals(listOf("Initial v2"), saved)

        val gate = CompletableDeferred<Unit>()
        blockFirstSave = gate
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

        assertEquals("Initial v2 +A +B", saved.last())
        assertEquals(EditorSaveState.SAVED, vm.uiState.value.saveState)
    }

    @Test
    fun `exposes load error when note cannot be read`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val vm = EditorViewModel(
            vaultId = "v1",
            notePath = VaultPath.of("Missing.md"),
            readNote = { _, _ -> throw IOException("File not found") },
            saveNote = { _, _, _ -> },
            appPreferences = AppPreferences(InMemoryDataStore<Preferences>(emptyPreferences())),
            appScope = backgroundScope,
        )

        runCurrent()
        assertFalse(vm.uiState.value.isLoading)
        assertEquals("File not found", vm.uiState.value.loadError)
    }
}
