package io.gitshard.gitshard.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface Route : NavKey {
    @Serializable
    data class VaultSetup(val canNavigateBack: Boolean = false) : Route

    @Serializable
    data object Workspace : Route

    @Serializable
    data class Editor(
        val vaultId: String,
        val notePath: String,
        val isNew: Boolean = false,
    ) : Route

    @Serializable
    data class Conflicts(val vaultId: String) : Route

    @Serializable
    data class Settings(val vaultId: String? = null) : Route

    @Serializable
    data class GitHistory(val vaultId: String) : Route
}
