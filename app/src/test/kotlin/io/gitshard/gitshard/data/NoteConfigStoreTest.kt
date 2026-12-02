package io.gitshard.gitshard.data

import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.data.prefs.NewFileLocation
import io.gitshard.gitshard.data.prefs.NoteConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NoteConfigStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `preserves unknown desktop keys and only patches modified fields`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = NoteConfigStore(dispatchers = AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val vaultRoot = tempFolder.newFolder("vault")
        val appJson = File(vaultRoot, ".obsidian/app.json").apply {
            parentFile?.mkdirs()
            writeText(
                """
                {
                  "vimMode": true,
                  "customPluginSetting": { "nested": 42 },
                  "newFileLocation": "root"
                }
                """.trimIndent(),
            )
        }

        store.updateAppConfig("v1", vaultRoot) {
            it.copy(
                newFileLocation = NewFileLocation.FOLDER,
                newFileFolderPath = "Inbox",
            )
        }

        val parsed = Json.parseToJsonElement(appJson.readText()).jsonObject
        assertTrue(parsed["vimMode"]!!.jsonPrimitive.boolean)
        assertEquals("42", parsed["customPluginSetting"]!!.jsonObject["nested"]!!.jsonPrimitive.content)
        assertEquals("folder", parsed["newFileLocation"]!!.jsonPrimitive.content)
        assertEquals("Inbox", parsed["newFileFolderPath"]!!.jsonPrimitive.content)
        assertFalse("strictLineBreaks" in parsed)

        val reloaded = store.readAppConfig(vaultRoot)
        assertEquals(NewFileLocation.FOLDER, reloaded.newFileLocation)
        assertEquals("Inbox", reloaded.newFileFolderPath)
    }

    @Test
    fun `returns sensible defaults when obsidian folder is absent and writes daily notes config`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = NoteConfigStore(dispatchers = AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val vaultRoot = tempFolder.newFolder("fresh-vault")

        val initial = store.readDailyNotesConfig(vaultRoot)
        assertEquals("YYYY-MM-DD", initial.format)
        assertEquals("", initial.folder)

        store.updateDailyNotesConfig("v1", vaultRoot) {
            it.copy(folder = "Daily", template = "Templates/Daily")
        }

        val updated = store.readDailyNotesConfig(vaultRoot)
        assertEquals("Daily", updated.folder)
        assertEquals("Templates/Daily", updated.template)
    }

    @Test(expected = Exception::class)
    fun `refuses to silently overwrite corrupted obsidian json on update`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = NoteConfigStore(dispatchers = AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val vaultRoot = tempFolder.newFolder("broken-vault")
        File(vaultRoot, ".obsidian/app.json").apply {
            parentFile?.mkdirs()
            writeText("{ not valid json")
        }

        store.updateAppConfig("v1", vaultRoot) { it.copy(strictLineBreaks = true) }
    }

    @Test
    fun `blocks overlapping updateConfig on same file until first write finishes`() = runBlocking {
        val store = NoteConfigStore(
            dispatchers = AppDispatchers(io = Dispatchers.IO, default = Dispatchers.Default, main = Dispatchers.Unconfined),
        )
        val vaultRoot = tempFolder.newFolder("concurrent-config")
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)

        val job1 = async(Dispatchers.IO) {
            store.updateAppConfig("v1", vaultRoot) { cfg ->
                firstEntered.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                cfg.copy(newFileLocation = NewFileLocation.FOLDER, newFileFolderPath = "Inbox")
            }
        }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

        val job2 = async(Dispatchers.IO) {
            store.updateAppConfig("v1", vaultRoot) { cfg ->
                secondEntered.countDown()
                cfg.copy(strictLineBreaks = true, useMarkdownLinks = true)
            }
        }

        assertFalse(secondEntered.await(150, TimeUnit.MILLISECONDS))
        releaseFirst.countDown()
        job1.await()
        job2.await()

        val finalConfig = store.readAppConfig(vaultRoot)
        assertEquals(NewFileLocation.FOLDER, finalConfig.newFileLocation)
        assertEquals("Inbox", finalConfig.newFileFolderPath)
        assertTrue(finalConfig.strictLineBreaks)
        assertTrue(finalConfig.useMarkdownLinks)
    }

    @Test
    fun `updateAppConfig acquires workTreeLock marks mutation and invokes callback only on actual change`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val lockManager = VaultLockManager()
        val mutatedVaults = ArrayList<String>()
        val store = NoteConfigStore(
            lockManager = lockManager,
            dispatchers = AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher),
            onVaultMutated = mutatedVaults::add,
        )
        val vaultRoot = tempFolder.newFolder("locked-config")

        store.updateAppConfig("v1", vaultRoot) { it }
        assertEquals(0L, lockManager.mutationVersion("v1"))
        assertTrue(mutatedVaults.isEmpty())

        store.updateAppConfig("v1", vaultRoot) { it.copy(showUnsupportedFiles = true) }
        assertEquals(1L, lockManager.mutationVersion("v1"))
        assertEquals(listOf("v1"), mutatedVaults)
    }
}
