package io.gitshard.gitshard.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import io.gitshard.gitshard.AppContainer
import io.gitshard.gitshard.feature.conflicts.ConflictsScreen
import io.gitshard.gitshard.feature.editor.EditorScreen
import io.gitshard.gitshard.feature.history.GitHistoryScreen
import io.gitshard.gitshard.feature.onboarding.VaultSetupScreen
import io.gitshard.gitshard.feature.settings.SettingsScreen
import io.gitshard.gitshard.feature.workspace.WorkspaceScreen

@Composable
fun GitShardNavDisplay(
    appContainer: AppContainer,
    startRoute: Route,
) {
    val backStack = rememberNavBackStack(startRoute)
    val navigator = remember(backStack) { Navigator(backStack) }

    NavDisplay(
        backStack = backStack,
        onBack = { navigator.pop() },
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        transitionSpec = { NavTransitions.forward() },
        popTransitionSpec = { NavTransitions.pop() },
        predictivePopTransitionSpec = { _ -> NavTransitions.predictivePop() },
        entryProvider = entryProvider {
            entry<Route.VaultSetup> { key ->
                val vm = viewModel { appContainer.vaultSetupViewModel() }
                VaultSetupScreen(
                    viewModel = vm,
                    canNavigateBack = key.canNavigateBack,
                    onBack = { navigator.pop() },
                    onVaultReady = {
                        if (!key.canNavigateBack || !navigator.pop()) {
                            navigator.replaceAll(Route.Workspace)
                        }
                    },
                )
            }

            entry<Route.Workspace> {
                val vm = viewModel { appContainer.workspaceViewModel() }
                WorkspaceScreen(
                    viewModel = vm,
                    onOpenNote = { vaultId, notePath, isNew ->
                        navigator.navigate(Route.Editor(vaultId, notePath, isNew = isNew))
                    },
                    onAddVault = {
                        navigator.navigate(Route.VaultSetup(canNavigateBack = true))
                    },
                    onRequireSetup = {
                        navigator.replaceAll(Route.VaultSetup(canNavigateBack = false))
                    },
                    onOpenConflicts = { vaultId ->
                        navigator.navigate(Route.Conflicts(vaultId))
                    },
                    onOpenSettings = { vaultId ->
                        navigator.navigate(Route.Settings(vaultId))
                    },
                    onOpenHistory = { vaultId ->
                        navigator.navigate(Route.GitHistory(vaultId))
                    },
                )
            }

            entry<Route.Editor> { key ->
                var persistedPath by rememberSaveable(key.vaultId, key.notePath) {
                    mutableStateOf(key.notePath)
                }
                var persistedIsNew by rememberSaveable(key.vaultId, key.notePath) {
                    mutableStateOf(key.isNew)
                }
                val vm = viewModel(key = "${key.vaultId}:${key.notePath}") {
                    appContainer.editorViewModel(key.vaultId, persistedPath, isNewNote = persistedIsNew)
                }
                val isInBackStack by remember(backStack, key) {
                    derivedStateOf { key in backStack }
                }
                val isTopOfBackStack by remember(backStack, key) {
                    derivedStateOf { backStack.lastOrNull() == key }
                }
                LaunchedEffect(isInBackStack) {
                    if (!isInBackStack) {
                        vm.flushOnExit()
                    }
                }
                EditorScreen(
                    viewModel = vm,
                    isActive = isTopOfBackStack,
                    onNoteStateChanged = { path, isNew ->
                        persistedPath = path
                        persistedIsNew = isNew
                    },
                    onOpenNote = { vaultId, notePath ->
                        navigator.navigate(Route.Editor(vaultId, notePath))
                    },
                    onBack = { navigator.pop() },
                )
            }

            entry<Route.Conflicts> { key ->
                val vm = viewModel(key = "conflicts:${key.vaultId}") {
                    appContainer.conflictsViewModel(key.vaultId)
                }
                ConflictsScreen(
                    viewModel = vm,
                    onBack = { navigator.pop() },
                    onOpenEditor = { vaultId, notePath ->
                        navigator.navigate(Route.Editor(vaultId, notePath))
                    },
                )
            }

            entry<Route.Settings> { key ->
                val vm = viewModel(key = "settings:${key.vaultId.orEmpty()}") {
                    appContainer.settingsViewModel(key.vaultId)
                }
                SettingsScreen(
                    viewModel = vm,
                    onBack = { navigator.pop() },
                    onVaultDeleted = { hasRemainingVaults ->
                        if (hasRemainingVaults) {
                            navigator.pop()
                        } else {
                            navigator.replaceAll(Route.VaultSetup(canNavigateBack = false))
                        }
                    },
                )
            }

            entry<Route.GitHistory> { key ->
                val vm = viewModel(key = "history:${key.vaultId}") {
                    appContainer.gitHistoryViewModel(key.vaultId)
                }
                GitHistoryScreen(
                    viewModel = vm,
                    onBack = { navigator.pop() },
                )
            }
        },
    )
}
