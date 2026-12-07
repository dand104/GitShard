package io.gitshard.gitshard.feature.settings

import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.AppSettings
import io.gitshard.gitshard.data.prefs.CredentialsReadResult
import io.gitshard.gitshard.data.prefs.CredentialsStore
import io.gitshard.gitshard.data.prefs.NewFileLocation
import io.gitshard.gitshard.data.prefs.NoteConfigStore
import io.gitshard.gitshard.data.prefs.ThemeMode
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryState
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.git.GitCredentials
import io.gitshard.gitshard.testutil.InMemoryDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.GeneralSecurityException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedClock: Clock = Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC)

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `updates vault git settings credentials and obsidian configs while validating inputs`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val dir = tempFolder.newFolder("vault-settings")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(
            VaultConfig(id = "v1", name = "Notes", rootPath = dir.path, defaultBranch = "main"),
            setActive = true,
        )

        var failDecrypt = true
        val credentialsStore = CredentialsStore(
            dataStore = InMemoryDataStore(emptyPreferences()),
            encrypt = { p, aad -> "$aad::$p" },
            decrypt = { e, aad ->
                if (failDecrypt) throw GeneralSecurityException("Invalidated")
                e.removePrefix("$aad::")
            },
            dispatchers = dispatchers,
        )
        credentialsStore.save("v1", GitCredentials.HttpsToken("old_tok", "alice"))

        val prefs = AppPreferences(InMemoryDataStore(emptyPreferences()))
        val noteConfigStore = NoteConfigStore(dispatchers = dispatchers)
        val remoteCalls = ArrayList<Triple<String, String?, String>>()

        val vm = createViewModel(
            initialVaultId = "v1",
            registry = registry,
            credentialsStore = credentialsStore,
            prefs = prefs,
            noteConfigStore = noteConfigStore,
            dispatchers = dispatchers,
            updateRemoteConfig = { id, url, branch -> remoteCalls.add(Triple(id, url, branch)) },
        )
        val store = ViewModelStore().apply { put("s", vm) }
        runCurrent()

        assertFalse(vm.uiState.value.isLoading)
        assertTrue(vm.uiState.value.credentialsDecryptionFailed)

        // Rejects insecure HTTP remote URL.
        vm.updateRemoteUrl("http://example.com/vault.git")
        vm.saveVaultSettings()
        runCurrent()
        assertNotNull(vm.uiState.value.vaultErrorMessage)
        assertTrue(remoteCalls.isEmpty())

        // Saves valid HTTPS remote, branch, and Git author.
        vm.updateVaultName("Personal Notes")
        vm.updateRemoteUrl("https://github.com/user/vault.git")
        vm.updateDefaultBranch("trunk")
        vm.updateAuthorName("Alice")
        vm.updateAuthorEmail("alice@example.com")
        vm.saveVaultSettings()
        runCurrent()

        assertNull(vm.uiState.value.vaultErrorMessage)
        assertEquals(listOf(Triple("v1", "https://github.com/user/vault.git", "trunk")), remoteCalls)
        val savedVault = registry.getVault("v1")!!
        assertEquals("Personal Notes", savedVault.name)
        assertEquals("Alice", savedVault.authorName)
        assertEquals("alice@example.com", savedVault.authorEmail)

        // Rejects empty token, then saves new token and clears TextFieldState.
        vm.saveCredentials()
        runCurrent()
        assertEquals("Enter an access token", vm.uiState.value.credentialsErrorMessage)

        failDecrypt = false
        vm.updateUsername("bob")
        vm.tokenState.edit { append("ghp_fresh") }
        vm.saveCredentials()
        runCurrent()

        assertFalse(vm.uiState.value.credentialsDecryptionFailed)
        assertTrue(vm.uiState.value.hasSavedCredentials)
        assertEquals("", vm.tokenState.text.toString())
        assertEquals(
            CredentialsReadResult.Available(GitCredentials.HttpsToken("ghp_fresh", "bob")),
            credentialsStore.read("v1"),
        )

        // Rejects invalid daily format, then saves valid Obsidian config.
        vm.updateDailyFormat("YYYY-[broken")
        vm.saveObsidianConfig()
        runCurrent()
        assertEquals("Invalid daily note date format", vm.uiState.value.obsidianErrorMessage)

        vm.updateNewFileLocation(NewFileLocation.FOLDER)
        vm.updateNewFileFolderPath("/Inbox/")
        vm.updateDailyFolder("/Daily/")
        vm.updateDailyFormat("YYYY-MM-DD")
        vm.updateTemplatesFolder("Templates")
        vm.updateShowUnsupportedFiles(true)
        vm.saveObsidianConfig()
        runCurrent()

        assertNull(vm.uiState.value.obsidianErrorMessage)
        val appCfg = noteConfigStore.readAppConfig(dir)
        assertEquals(NewFileLocation.FOLDER, appCfg.newFileLocation)
        assertEquals("Inbox", appCfg.newFileFolderPath)
        assertTrue(appCfg.showUnsupportedFiles)
        assertEquals("Daily", noteConfigStore.readDailyNotesConfig(dir).folder)
        assertEquals("Templates", noteConfigStore.readTemplatesConfig(dir).folder)

        // Updates AppPreferences.
        vm.setThemeMode(ThemeMode.DARK)
        vm.setDynamicColor(false)
        vm.stepEditorFontSize(20)
        vm.setEditorMonospace(true)
        vm.setAutoSyncEnabled(false)
        vm.setSyncOnMeteredNetwork(false)
        vm.setSyncIntervalMinutes(60)
        vm.setSessionSyncIntervalMinutes(5)
        runCurrent()

        val settings = prefs.current()
        assertEquals(ThemeMode.DARK, settings.themeMode)
        assertFalse(settings.dynamicColor)
        assertEquals(AppSettings.MAX_FONT_SIZE_SP, settings.editorFontSizeSp)
        assertTrue(settings.editorMonospace)
        assertFalse(settings.autoSyncEnabled)
        assertFalse(settings.syncOnMeteredNetwork)
        assertEquals(60, settings.syncIntervalMinutes)
        assertEquals(5, settings.sessionSyncIntervalMinutes)

        store.clear()
    }

    @Test
    fun `deleteVault executes cleanup in order and reports remaining vaults`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val dir1 = tempFolder.newFolder("vault-del-1").apply { File(this, "Home.md").writeText("# 1") }
        val dir2 = tempFolder.newFolder("vault-del-2")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        registry.upsert(VaultConfig(id = "v1", name = "First", rootPath = dir1.path), setActive = true)
        registry.upsert(VaultConfig(id = "v2", name = "Second", rootPath = dir2.path))

        val credentialsStore = CredentialsStore(
            dataStore = InMemoryDataStore(emptyPreferences()),
            encrypt = { p, _ -> p },
            decrypt = { e, _ -> e },
            dispatchers = dispatchers,
        )
        credentialsStore.save("v1", GitCredentials.HttpsToken("tok"))

        val callOrder = ArrayList<String>()
        val vm = createViewModel(
            initialVaultId = "v1",
            registry = registry,
            credentialsStore = credentialsStore,
            prefs = AppPreferences(InMemoryDataStore(emptyPreferences())),
            noteConfigStore = NoteConfigStore(dispatchers = dispatchers),
            dispatchers = dispatchers,
            clearSyncState = { id ->
                assertNull(registry.getVault(id))
                callOrder.add("clearSync:$id")
            },
            clearVaultIndex = { id ->
                assertTrue(dir1.exists())
                assertEquals(listOf("clearSync:$id"), callOrder)
                assertEquals(CredentialsReadResult.Empty, credentialsStore.read(id))
                callOrder.add("clearIndex:$id")
            },
            releaseGitLock = { dir ->
                assertFalse(dir.exists())
                callOrder.add("releaseGitLock:${dir.name}")
            },
            releaseWorkTreeLock = { id -> callOrder.add("releaseWorkTreeLock:$id") },
        )
        val store = ViewModelStore().apply { put("s", vm) }
        val events = ArrayList<SettingsEvent>()
        val eventJob = launch { vm.events.collect(events::add) }
        runCurrent()

        vm.deleteVault()
        runCurrent()

        assertFalse(dir1.exists())
        assertNull(registry.getVault("v1"))
        assertEquals("v2", registry.getActiveVault()?.id)
        assertEquals(
            listOf("clearSync:v1", "clearIndex:v1", "releaseGitLock:vault-del-1", "releaseWorkTreeLock:v1"),
            callOrder,
        )
        assertEquals(listOf(SettingsEvent.VaultDeleted(hasRemainingVaults = true)), events)

        eventJob.cancel()
        store.clear()
    }

    private fun TestScope.createViewModel(
        initialVaultId: String?,
        registry: VaultRegistryStore,
        credentialsStore: CredentialsStore,
        prefs: AppPreferences,
        noteConfigStore: NoteConfigStore,
        dispatchers: AppDispatchers,
        clearSyncState: suspend (String) -> Unit = {},
        updateRemoteConfig: suspend (String, String?, String) -> Unit = { _, _, _ -> },
        clearVaultIndex: suspend (String) -> Unit = {},
        releaseGitLock: suspend (File) -> Unit = {},
        releaseWorkTreeLock: suspend (String) -> Unit = {},
    ): SettingsViewModel = SettingsViewModel(
        initialVaultId = initialVaultId,
        vaultRegistry = registry,
        credentialsStore = credentialsStore,
        appPreferences = prefs,
        noteConfigStore = noteConfigStore,
        clearSyncState = clearSyncState,
        updateRemoteConfig = updateRemoteConfig,
        clearVaultIndex = clearVaultIndex,
        releaseGitLock = releaseGitLock,
        releaseWorkTreeLock = releaseWorkTreeLock,
        dispatchers = dispatchers,
        clock = fixedClock,
    )
}
