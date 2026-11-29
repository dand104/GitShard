package io.gitshard.gitshard.feature.onboarding

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.VaultIndexer
import io.gitshard.gitshard.data.VaultStorage
import io.gitshard.gitshard.data.prefs.CredentialsStore
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.git.GitAuthor
import io.gitshard.gitshard.git.GitClient
import io.gitshard.gitshard.git.GitCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.time.Clock

enum class VaultSetupMode {
    CREATE,
    CLONE,
}

data class VaultSetupUiState(
    val mode: VaultSetupMode = VaultSetupMode.CREATE,
    val vaultName: String = "",
    val remoteUrl: String = "",
    val branch: String = "",
    val username: String = "",
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val completedVaultId: String? = null,
)

class VaultSetupViewModel internal constructor(
    private val vaultsRootDir: File,
    private val vaultRegistry: VaultRegistryStore,
    private val credentialsStore: CredentialsStore,
    private val gitClient: GitClient,
    private val storage: VaultStorage,
    private val syncVaultIndex: suspend (vaultId: String, vaultRoot: File) -> Unit,
    private val clearVaultIndex: suspend (vaultId: String) -> Unit,
    private val dispatchers: AppDispatchers = AppDispatchers(),
    private val clock: Clock = Clock.systemUTC(),
) : ViewModel() {

    constructor(
        vaultsRootDir: File,
        vaultRegistry: VaultRegistryStore,
        credentialsStore: CredentialsStore,
        gitClient: GitClient,
        storage: VaultStorage,
        indexer: VaultIndexer,
        dispatchers: AppDispatchers = AppDispatchers(),
        clock: Clock = Clock.systemUTC(),
    ) : this(
        vaultsRootDir = vaultsRootDir,
        vaultRegistry = vaultRegistry,
        credentialsStore = credentialsStore,
        gitClient = gitClient,
        storage = storage,
        syncVaultIndex = { id, root -> indexer.syncWithDisk(id, root) },
        clearVaultIndex = indexer::clearVaultIndex,
        dispatchers = dispatchers,
        clock = clock,
    )

    val tokenState = TextFieldState()

    private val _uiState = MutableStateFlow(VaultSetupUiState())
    val uiState: StateFlow<VaultSetupUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            snapshotFlow { tokenState.text.toString() }
                .drop(1)
                .collect {
                    _uiState.update { it.copy(errorMessage = null) }
                }
        }
    }

    fun setMode(mode: VaultSetupMode) {
        _uiState.update { it.copy(mode = mode, errorMessage = null) }
    }

    fun updateVaultName(value: String) {
        _uiState.update { it.copy(vaultName = value, errorMessage = null) }
    }

    fun updateRemoteUrl(value: String) {
        _uiState.update { it.copy(remoteUrl = value, errorMessage = null) }
    }

    fun updateBranch(value: String) {
        _uiState.update { it.copy(branch = value, errorMessage = null) }
    }

    fun updateUsername(value: String) {
        _uiState.update { it.copy(username = value, errorMessage = null) }
    }

    fun submit() {
        val state = _uiState.value
        if (state.isSubmitting) return

        when (state.mode) {
            VaultSetupMode.CREATE -> createLocalVault(state)
            VaultSetupMode.CLONE -> cloneGitVault(state)
        }
    }

    private fun createLocalVault(state: VaultSetupUiState) {
        val name = state.vaultName.trim().ifEmpty { "Notes" }
        _uiState.update { it.copy(isSubmitting = true, errorMessage = null) }

        viewModelScope.launch {
            val vaultId = vaultRegistry.generateVaultId()
            val vaultDir = File(vaultsRootDir, vaultId)
            try {
                withContext(dispatchers.io) { vaultsRootDir.mkdirs() }
                gitClient.init(vaultDir, defaultBranch = DEFAULT_BRANCH)
                storage.writeText(
                    vaultRoot = vaultDir,
                    path = VaultPath.of("Home.md"),
                    content = "# $name\n\n",
                )
                gitClient.commitAllIfDirty(vaultDir, "Initial commit", GitAuthor.DEFAULT)
                syncVaultIndex(vaultId, vaultDir)

                vaultRegistry.upsert(
                    vault = VaultConfig(
                        id = vaultId,
                        name = name,
                        rootPath = vaultDir.path,
                        defaultBranch = DEFAULT_BRANCH,
                        createdAtEpochMillis = clock.millis(),
                    ),
                    setActive = true,
                )
                _uiState.update { it.copy(isSubmitting = false, completedVaultId = vaultId) }
            } catch (e: CancellationException) {
                cleanupFailedVault(vaultId, vaultDir)
                throw e
            } catch (e: Exception) {
                cleanupFailedVault(vaultId, vaultDir)
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        errorMessage = e.readableMessage(),
                    )
                }
            }
        }
    }

    private fun cloneGitVault(state: VaultSetupUiState) {
        val url = state.remoteUrl.trim()
        val validationError = validateRemoteUrl(url)
        if (validationError != null) {
            _uiState.update { it.copy(errorMessage = validationError) }
            return
        }

        val name = state.vaultName.trim().ifEmpty { inferVaultName(url) }
        val requestedBranch = state.branch.trim().takeIf { it.isNotEmpty() }
        val credentials = buildCredentials(state.username, tokenState.text.toString())

        _uiState.update { it.copy(isSubmitting = true, errorMessage = null) }

        viewModelScope.launch {
            val vaultId = vaultRegistry.generateVaultId()
            val vaultDir = File(vaultsRootDir, vaultId)
            try {
                withContext(dispatchers.io) { vaultsRootDir.mkdirs() }
                gitClient.clone(
                    remoteUrl = url,
                    targetDir = vaultDir,
                    credentials = credentials,
                    branch = requestedBranch,
                )
                val resolvedBranch = gitClient.status(vaultDir).branch
                    ?.takeIf { it.isNotBlank() }
                    ?: requestedBranch
                    ?: DEFAULT_BRANCH

                credentialsStore.save(vaultId, credentials)
                syncVaultIndex(vaultId, vaultDir)

                vaultRegistry.upsert(
                    vault = VaultConfig(
                        id = vaultId,
                        name = name,
                        rootPath = vaultDir.path,
                        remoteUrl = url,
                        defaultBranch = resolvedBranch,
                        createdAtEpochMillis = clock.millis(),
                    ),
                    setActive = true,
                )
                _uiState.update { it.copy(isSubmitting = false, completedVaultId = vaultId) }
            } catch (e: CancellationException) {
                cleanupFailedVault(vaultId, vaultDir)
                throw e
            } catch (e: Exception) {
                cleanupFailedVault(vaultId, vaultDir)
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        errorMessage = e.readableMessage(),
                    )
                }
            }
        }
    }

    private suspend fun cleanupFailedVault(vaultId: String, vaultDir: File) {
        withContext(NonCancellable) {
            runCatching {
                credentialsStore.clear(vaultId)
            }
            runCatching {
                clearVaultIndex(vaultId)
            }
            withContext(dispatchers.io) {
                runCatching { vaultDir.deleteRecursively() }
            }
        }
    }

    internal fun validateRemoteUrl(url: String): String? {
        if (url.isEmpty()) return "Enter a repository URL"
        if (url.startsWith("git@") || url.startsWith("ssh://", ignoreCase = true)) {
            return "SSH URLs are not supported yet. Use an HTTPS repository URL."
        }
        if (url.startsWith("http://", ignoreCase = true)) {
            return "Insecure HTTP URLs are not supported. Use an HTTPS repository URL."
        }
        if (url.startsWith("file://", ignoreCase = true)) {
            return "Local file URLs are not supported. Use an HTTPS repository URL."
        }
        if (!url.startsWith("https://", ignoreCase = true)) {
            return "Repository URL must start with https://"
        }
        val parsed = runCatching { URI(url) }.getOrNull()
            ?: return "Enter a valid repository URL"
        if (parsed.host.isNullOrBlank()) return "Enter a valid repository URL"
        return null
    }

    internal fun inferVaultName(url: String): String {
        val withoutScheme = url
            .substringBefore('?')
            .substringBefore('#')
            .substringAfter("://")
            .trimEnd('/')
        val lastSegment = withoutScheme
            .substringAfterLast('/')
            .let { if (it.endsWith(".git", ignoreCase = true)) it.dropLast(4) else it }
            .trim()
        return lastSegment.ifEmpty { "Vault" }
    }

    private fun buildCredentials(username: String, token: String): GitCredentials {
        val cleanedToken = token.trim()
        if (cleanedToken.isEmpty()) return GitCredentials.None
        return GitCredentials.HttpsToken(
            token = cleanedToken,
            username = username.trim().ifEmpty { "git" },
        )
    }

    private fun Throwable.readableMessage(): String =
        generateSequence(this) { it.cause }
            .firstNotNullOfOrNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
            ?: "Operation failed"

    private companion object {
        const val DEFAULT_BRANCH = "main"
    }
}
