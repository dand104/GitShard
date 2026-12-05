package io.gitshard.gitshard.feature.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.git.GitClient
import io.gitshard.gitshard.git.GitCommit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GitHistoryUiState(
    val vaultName: String = "",
    val isLoading: Boolean = true,
    val commits: List<GitCommit> = emptyList(),
    val errorMessage: String? = null,
    val expandedCommitId: String? = null,
)

class GitHistoryViewModel(
    private val vaultId: String,
    private val vaultRegistry: VaultRegistryStore,
    private val gitClient: GitClient,
) : ViewModel() {

    private val _uiState = MutableStateFlow(GitHistoryUiState())
    val uiState: StateFlow<GitHistoryUiState> = _uiState.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                val vault = vaultRegistry.getVault(vaultId)
                    ?: throw IllegalStateException("Vault '$vaultId' is not registered")
                val commits = if (vault.rootDir.isDirectory && gitClient.isGitRepository(vault.rootDir)) {
                    gitClient.log(vault.rootDir, limit = DEFAULT_LIMIT)
                } else {
                    emptyList()
                }
                _uiState.update {
                    it.copy(
                        vaultName = vault.name,
                        isLoading = false,
                        commits = commits,
                        errorMessage = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.message ?: "Failed to load commit history",
                    )
                }
            }
        }
    }

    fun toggleCommitExpanded(commitId: String) {
        _uiState.update { state ->
            val next = if (state.expandedCommitId == commitId) null else commitId
            state.copy(expandedCommitId = next)
        }
    }

    private companion object {
        const val DEFAULT_LIMIT = 50
    }
}
