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
    data class Editor(val vaultId: String, val notePath: String) : Route
}
