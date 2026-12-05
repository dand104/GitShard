package io.gitshard.gitshard.feature.onboarding

import androidx.datastore.preferences.core.emptyPreferences
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.VaultStorage
import io.gitshard.gitshard.data.prefs.CredentialsStore
import io.gitshard.gitshard.data.prefs.VaultRegistryState
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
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
import io.gitshard.gitshard.git.jgit.JGitClient
import io.gitshard.gitshard.testutil.InMemoryDataStore
import io.gitshard.gitshard.testutil.IsolatedJGitRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class VaultSetupViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val isolatedJGit = IsolatedJGitRule()

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `validates remote urls and infers vault names across edge cases`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)

        val vm = VaultSetupViewModel(
            vaultsRootDir = tempFolder.newFolder("vaults"),
            vaultRegistry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers),
            credentialsStore = CredentialsStore(
                dataStore = InMemoryDataStore(emptyPreferences()),
                encrypt = { p, _ -> p },
                decrypt = { e, _ -> e },
                dispatchers = dispatchers,
            ),
            gitClient = JGitClient(dispatchers),
            storage = VaultStorage(dispatchers),
            syncVaultIndex = { _, _ -> },
            clearVaultIndex = {},
            dispatchers = dispatchers,
        )

        assertNotNull(vm.validateRemoteUrl(""))
        assertNotNull(vm.validateRemoteUrl("git@github.com:u/repo.git"))
        assertNotNull(vm.validateRemoteUrl("ssh://github.com/u/repo.git"))
        assertNotNull(vm.validateRemoteUrl("https://"))
        assertNotNull(vm.validateRemoteUrl("http://github.com/u/repo.git"))
        assertNotNull(vm.validateRemoteUrl("file:///tmp/repo.git"))
        assertNotNull(vm.validateRemoteUrl("https:///only-path"))
        assertNotNull(vm.validateRemoteUrl("https://github.com/u/my repo.git"))
        assertNotNull(vm.validateRemoteUrl("https://:8443/u/repo.git"))
        assertNull(vm.validateRemoteUrl("https://github.com/u/my-notes.git"))
        assertNull(vm.validateRemoteUrl("HTTPS://github.com/u/my-notes.git"))
        assertNull(vm.validateRemoteUrl("https://192.168.1.10:8443/u/vault.git"))
        assertNull(vm.validateRemoteUrl("https://[::1]:8443/u/vault.git"))

        assertEquals("my-notes", vm.inferVaultName("https://github.com/u/my-notes.git/"))
        assertEquals("MyNotes", vm.inferVaultName("https://github.com/u/MyNotes.GIT?ref=main"))
        assertEquals("Vault", vm.inferVaultName("https://"))
    }

    @Test
    fun `creates local vault with initial Home note and registers it as active`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultsRoot = tempFolder.newFolder("vaults")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        val indexedVaults = ArrayList<String>()

        val vm = VaultSetupViewModel(
            vaultsRootDir = vaultsRoot,
            vaultRegistry = registry,
            credentialsStore = CredentialsStore(
                dataStore = InMemoryDataStore(emptyPreferences()),
                encrypt = { p, _ -> p },
                decrypt = { e, _ -> e },
                dispatchers = dispatchers,
            ),
            gitClient = JGitClient(dispatchers),
            storage = VaultStorage(dispatchers),
            syncVaultIndex = { id, _ -> indexedVaults.add(id) },
            clearVaultIndex = {},
            dispatchers = dispatchers,
        )

        vm.updateVaultName("Second Brain")
        vm.submit()
        advanceUntilIdle()

        val completedId = vm.uiState.value.completedVaultId
        assertNotNull(completedId)
        assertFalse(vm.uiState.value.isSubmitting)
        assertEquals(listOf(completedId), indexedVaults)

        val active = registry.getActiveVault()
        assertEquals("Second Brain", active?.name)
        assertEquals("# Second Brain\n\n", File(active!!.rootDir, "Home.md").readText())
    }

    @Test
    fun `cleans up directory credentials and index when clone fails`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = AppDispatchers(dispatcher, dispatcher, dispatcher)
        val vaultsRoot = tempFolder.newFolder("vaults-fail")
        val registry = VaultRegistryStore(InMemoryDataStore(VaultRegistryState()), dispatchers)
        val credentials = CredentialsStore(
            dataStore = InMemoryDataStore(emptyPreferences()),
            encrypt = { p, _ -> p },
            decrypt = { e, _ -> e },
            dispatchers = dispatchers,
        )
        var clearedIndexId: String? = null
        var createdDir: File? = null

        val failingGit = object : GitClient {
            override suspend fun init(repoDir: File, defaultBranch: String) = Unit
            override suspend fun clone(remoteUrl: String, targetDir: File, credentials: GitCredentials, branch: String?) {
                createdDir = targetDir
                targetDir.mkdirs()
                File(targetDir, "partial.tmp").writeText("partial")
            }
            override suspend fun fetch(repoDir: File, credentials: GitCredentials) = FetchResult.NoRemote
            override suspend fun mergeFetched(repoDir: File, author: GitAuthor) = PullResult.UpToDate
            override suspend fun isGitRepository(dir: File): Boolean = true
            override suspend fun status(repoDir: File): GitStatusSnapshot =
                GitStatusSnapshot("main", GitRepoState.CLEAN, emptyList(), emptySet())
            override suspend fun commitAllIfDirty(repoDir: File, message: String, author: GitAuthor) =
                CommitResult.NothingToCommit
            override suspend fun pull(repoDir: File, credentials: GitCredentials, author: GitAuthor) = PullResult.UpToDate
            override suspend fun push(repoDir: File, credentials: GitCredentials) = PushResult.UpToDate
            override suspend fun diffPaths(repoDir: File, fromCommit: String?, toCommit: String) = emptySet<VaultPath>()
            override suspend fun log(repoDir: File, limit: Int) = emptyList<GitCommit>()
            override suspend fun markResolved(repoDir: File, path: VaultPath, deleted: Boolean) = Unit
            override suspend fun abortMerge(repoDir: File) = Unit
            override suspend fun setRemoteUrl(repoDir: File, remoteUrl: String?, defaultBranch: String) = Unit
            override suspend fun clearStaleLocks(repoDir: File) = false
            override suspend fun releaseLock(repoDir: File) = Unit
        }

        val vm = VaultSetupViewModel(
            vaultsRootDir = vaultsRoot,
            vaultRegistry = registry,
            credentialsStore = credentials,
            gitClient = failingGit,
            storage = VaultStorage(dispatchers),
            syncVaultIndex = { _, _ -> throw IOException("Index failed") },
            clearVaultIndex = { clearedIndexId = it },
            dispatchers = dispatchers,
        )

        vm.setMode(VaultSetupMode.CLONE)
        vm.updateRemoteUrl("https://github.com/user/private-vault.git")
        vm.tokenState.edit { append("ghp_secret") }
        vm.submit()
        advanceUntilIdle()

        assertNull(vm.uiState.value.completedVaultId)
        assertEquals("Index failed", vm.uiState.value.errorMessage)
        assertTrue(registry.getAllVaults().isEmpty())
        assertNotNull(clearedIndexId)
        assertEquals(GitCredentials.None, credentials.get(clearedIndexId!!))
        assertFalse(createdDir!!.exists())
    }
}
