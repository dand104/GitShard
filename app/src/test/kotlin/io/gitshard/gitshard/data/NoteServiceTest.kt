package io.gitshard.gitshard.data

import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.prefs.NoteConfigStore
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryState
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.testutil.InMemoryDataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class NoteServiceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedClock: Clock = Clock.fixed(Instant.parse("2026-11-28T14:05:00Z"), ZoneOffset.UTC)

    @Test
    fun `saveNoteGuarded enforces CAS detects deletion and allows forced overwrite`() = runTest {
        val vaultDir = tempFolder.newFolder("vault-cas")
        val lockManager = VaultLockManager()
        val mutated = ArrayList<String>()
        val service = createService(vaultDir, lockManager, onVaultMutated = mutated::add)
        val path = VaultPath.of("Notes/Spec.md")

        service.saveNote("v1", path, "v1")
        mutated.clear()
        val versionAfterV1 = lockManager.mutationVersion("v1")

        val ok = service.saveNoteGuarded("v1", path, "v2", expectedBaseContent = "v1")
        assertTrue(ok is SaveNoteResult.Saved)
        assertEquals("v2", service.readNote("v1", path))
        assertEquals(listOf("v1"), mutated)
        assertTrue(lockManager.mutationVersion("v1") > versionAfterV1)

        mutated.clear()
        val versionBeforeConflict = lockManager.mutationVersion("v1")
        val conflict = service.saveNoteGuarded("v1", path, "stale edit", expectedBaseContent = "v1")
        assertEquals(SaveNoteResult.Conflict("v2"), conflict)
        assertEquals("v2", service.readNote("v1", path))
        assertTrue(mutated.isEmpty())
        assertEquals(versionBeforeConflict, lockManager.mutationVersion("v1"))

        val forced = service.saveNoteGuarded("v1", path, "forced v3", expectedBaseContent = null)
        assertTrue(forced is SaveNoteResult.Saved)
        assertEquals("forced v3", service.readNote("v1", path))

        assertTrue(service.deleteNote("v1", path))
        mutated.clear()
        val deleted = service.saveNoteGuarded("v1", path, "resurrect?", expectedBaseContent = "forced v3")
        assertEquals(SaveNoteResult.DeletedExternally, deleted)
        assertFalse(File(vaultDir, path.value).exists())
        assertTrue(mutated.isEmpty())
    }

    @Test
    fun `saveConflictCopy allocates unique sibling notes without overwriting original`() = runTest {
        val vaultDir = tempFolder.newFolder("vault-conflict-copy")
        val service = createService(vaultDir)
        val original = VaultPath.of("Projects/Plan.md")

        service.saveNote("v1", original, "Remote version")

        val firstCopy = service.saveConflictCopy("v1", original, "Local draft 1")
        val secondCopy = service.saveConflictCopy("v1", original, "Local draft 2")

        assertEquals(VaultPath.of("Projects/Plan (conflict 2026-11-28 14-05).md"), firstCopy)
        assertEquals(VaultPath.of("Projects/Plan (conflict 2026-11-28 14-05) 1.md"), secondCopy)
        assertEquals("Remote version", service.readNote("v1", original))
        assertEquals("Local draft 1", service.readNote("v1", firstCopy))
        assertEquals("Local draft 2", service.readNote("v1", secondCopy))
    }

    @Test
    fun `readNote waits for in-flight saveNote under shared workTreeLock`() = runTest {
        val vaultDir = tempFolder.newFolder("vault-race")
        val indexEntered = CompletableDeferred<Unit>()
        val releaseIndex = CompletableDeferred<Unit>()
        var blockFirstIndex = true

        val service = createService(
            vaultDir = vaultDir,
            onIndexSingleFile = { _, _, _, _ ->
                if (blockFirstIndex) {
                    blockFirstIndex = false
                    indexEntered.complete(Unit)
                    releaseIndex.await()
                }
            },
        )
        val path = VaultPath.of("Home.md")

        val saveJob = async { service.saveNote("v1", path, "Fresh content") }
        indexEntered.await()

        val readJob = async { service.readNote("v1", path) }
        runCurrent()
        assertFalse(readJob.isCompleted)

        releaseIndex.complete(Unit)
        saveJob.await()
        assertEquals("Fresh content", readJob.await())
    }

    @Test
    fun `openOrCreateDailyNote falls back to ISO date on malformed daily format instead of raw placeholder`() = runTest {
        val vaultDir = tempFolder.newFolder("vault-daily-fallback")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val config = NoteConfigStore(dispatchers = dispatchers)
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "Test", rootPath = vaultDir.path), setActive = true)
        val service = NoteService(
            vaultRegistry = registry,
            storage = VaultStorage(dispatchers),
            indexSingleFile = { _, _, _, _ -> },
            reindexPaths = { _, _, _ -> },
            config = config,
            clock = fixedClock,
        )

        config.updateDailyNotesConfig("v1", vaultDir) {
            it.copy(folder = "Daily", format = "YYYY-[unclosed")
        }
        val unclosedResult = service.openOrCreateDailyNote("v1", LocalDate.of(2026, 11, 28))
        assertTrue(unclosedResult.created)
        assertEquals(VaultPath.of("Daily/2026-11-28.md"), unclosedResult.path)

        config.updateDailyNotesConfig("v1", vaultDir) {
            it.copy(folder = "Daily", format = "MMMMMMM")
        }
        val invalidTokenResult = service.openOrCreateDailyNote("v1", LocalDate.of(2026, 11, 29))
        assertTrue(invalidTokenResult.created)
        assertEquals(VaultPath.of("Daily/2026-11-29.md"), invalidTokenResult.path)
        assertFalse(invalidTokenResult.path.value.contains("{{"))
    }

    @Test
    fun `archives restores favorites and creates folders preserving relative paths`() = runTest {
        val vaultDir = tempFolder.newFolder("vault-archive-fav")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val config = NoteConfigStore(dispatchers = dispatchers)
        val service = createService(vaultDir)

        val folder = service.createFolder("v1", "Projects")
        assertEquals(VaultPath.of("Projects"), folder)
        assertTrue(File(vaultDir, "Projects").isDirectory)

        val original = VaultPath.of("Projects/Plan.md")
        service.saveNote("v1", original, "# Plan\n")

        assertTrue(service.toggleFavorite("v1", original))
        assertEquals(setOf("Projects/Plan.md"), config.readBookmarkedPaths(vaultDir))

        val archived = service.archiveNote("v1", original)
        assertEquals(VaultPath.of("Archive/Projects/Plan.md"), archived)
        assertTrue(NoteService.isArchivedPath(archived.value))
        assertTrue(config.readBookmarkedPaths(vaultDir).isEmpty())

        val restored = service.restoreNote("v1", archived)
        assertEquals(original, restored)
        assertFalse(File(vaultDir, archived.value).exists())
        assertFalse(File(vaultDir, NoteService.ARCHIVE_FOLDER).exists())
        assertEquals("# Plan\n", service.readNote("v1", original))
    }

    @Test
    fun `renameNoteByTitle enforces same validation rules as rename dialog`() = runTest {
        val vaultDir = tempFolder.newFolder("vault-rename-validation")
        val service = createService(vaultDir)
        val original = VaultPath.of("Inbox/Draft.md")
        service.saveNote("v1", original, "# Draft\n")

        assertTrue(runCatching { service.renameNoteByTitle("v1", original, "Bad:Name") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { service.renameNoteByTitle("v1", original, ".hidden") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { service.renameNoteByTitle("v1", original, "Sub/Path") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { service.createFolder("v1", "Bad:Folder") }.exceptionOrNull() is IllegalArgumentException)

        val renamed = service.renameNoteByTitle("v1", original, "  Final Plan.MD  ")
        assertEquals(VaultPath.of("Inbox/Final Plan.md"), renamed)
        assertEquals("# Draft\n", service.readNote("v1", renamed))
    }

    private suspend fun TestScope.createService(
        vaultDir: File,
        lockManager: VaultLockManager = VaultLockManager(),
        onIndexSingleFile: suspend (String, File, VaultPath, String?) -> Unit = { _, _, _, _ -> },
        onVaultMutated: (String) -> Unit = {},
    ): NoteService {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "Test", rootPath = vaultDir.path), setActive = true)

        return NoteService(
            vaultRegistry = registry,
            storage = VaultStorage(dispatchers),
            indexSingleFile = onIndexSingleFile,
            reindexPaths = { _, _, _ -> },
            config = NoteConfigStore(dispatchers = dispatchers),
            lockManager = lockManager,
            clock = fixedClock,
            onVaultMutated = onVaultMutated,
        )
    }
}
