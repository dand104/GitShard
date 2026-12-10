package io.gitshard.gitshard

import android.content.Context
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.KeystoreCipher
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.NoteService
import io.gitshard.gitshard.data.VaultIndexer
import io.gitshard.gitshard.data.VaultStorage
import io.gitshard.gitshard.data.db.VaultDatabase
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.AppSettings
import io.gitshard.gitshard.data.prefs.CredentialsStore
import io.gitshard.gitshard.data.prefs.NoteConfigStore
import io.gitshard.gitshard.data.prefs.VaultRegistryState
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.data.sync.GitSyncWorkerFactory
import io.gitshard.gitshard.data.sync.VaultSyncCoordinator
import io.gitshard.gitshard.data.sync.WorkManagerSyncScheduler
import io.gitshard.gitshard.feature.conflicts.ConflictsViewModel
import io.gitshard.gitshard.feature.editor.EditorViewModel
import io.gitshard.gitshard.feature.history.GitHistoryViewModel
import io.gitshard.gitshard.feature.onboarding.VaultSetupViewModel
import io.gitshard.gitshard.feature.settings.SettingsViewModel
import io.gitshard.gitshard.feature.workspace.WorkspaceViewModel
import io.gitshard.gitshard.git.GitClient
import io.gitshard.gitshard.git.jgit.JGitClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import java.io.File

class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    val dispatchers = AppDispatchers()
    val appScope = CoroutineScope(SupervisorJob() + dispatchers.default)

    val vaultsRootDir: File = File(appContext.filesDir, "vaults")

    val appPreferences: AppPreferences = AppPreferences.create(appContext, appScope)
    val vaultRegistry: VaultRegistryStore = VaultRegistryStore.create(appContext, appScope, dispatchers)
    val credentialsStore: CredentialsStore = CredentialsStore.create(
        context = appContext,
        scope = appScope,
        cipher = KeystoreCipher(),
        dispatchers = dispatchers,
    )

    val appSettings: StateFlow<AppSettings> = appPreferences.settings.stateIn(
        scope = appScope,
        started = SharingStarted.Eagerly,
        initialValue = AppSettings(),
    )

    val vaultRegistryState: StateFlow<VaultRegistryState?> = vaultRegistry.state.stateIn(
        scope = appScope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )

    val database: VaultDatabase = VaultDatabase.create(appContext)
    val vaultStorage: VaultStorage = VaultStorage(dispatchers)
    val vaultLockManager: VaultLockManager = VaultLockManager()
    val vaultIndexer: VaultIndexer = VaultIndexer(
        database = database,
        storage = vaultStorage,
        lockManager = vaultLockManager,
        dispatchers = dispatchers,
    )

    val gitClient: GitClient = JGitClient(dispatchers)

    val backgroundSyncScheduler: WorkManagerSyncScheduler = WorkManagerSyncScheduler(appContext)

    val syncCoordinator: VaultSyncCoordinator = VaultSyncCoordinator(
        vaultRegistry = vaultRegistry,
        credentialsStore = credentialsStore,
        appPreferences = appPreferences,
        gitClient = gitClient,
        indexer = vaultIndexer,
        scope = appScope,
        lockManager = vaultLockManager,
        backgroundScheduler = backgroundSyncScheduler,
        dispatchers = dispatchers,
    )

    val noteConfigStore: NoteConfigStore = NoteConfigStore(
        lockManager = vaultLockManager,
        dispatchers = dispatchers,
        onVaultMutated = syncCoordinator::markVaultDirty,
    )

    val noteService: NoteService = NoteService(
        vaultRegistry = vaultRegistry,
        storage = vaultStorage,
        indexer = vaultIndexer,
        config = noteConfigStore,
        lockManager = vaultLockManager,
        onVaultMutated = syncCoordinator::markVaultDirty,
    )

    val workerFactory: GitSyncWorkerFactory = GitSyncWorkerFactory(
        syncCoordinator = syncCoordinator,
        appPreferences = appPreferences,
    )

    fun vaultSetupViewModel(): VaultSetupViewModel = VaultSetupViewModel(
        vaultsRootDir = vaultsRootDir,
        vaultRegistry = vaultRegistry,
        credentialsStore = credentialsStore,
        gitClient = gitClient,
        storage = vaultStorage,
        indexer = vaultIndexer,
        dispatchers = dispatchers,
    )

    fun workspaceViewModel(): WorkspaceViewModel = WorkspaceViewModel(
        vaultRegistry = vaultRegistry,
        noteDao = database.noteDao(),
        taskDao = database.taskDao(),
        graphDao = database.graphDao(),
        storage = vaultStorage,
        noteConfigStore = noteConfigStore,
        lockManager = vaultLockManager,
        indexer = vaultIndexer,
        noteService = noteService,
        syncCoordinator = syncCoordinator,
        dispatchers = dispatchers,
    )

    fun editorViewModel(vaultId: String, notePath: String, isNewNote: Boolean = false): EditorViewModel = EditorViewModel(
        vaultId = vaultId,
        notePath = VaultPath.of(notePath),
        isNewNote = isNewNote,
        noteService = noteService,
        noteDao = database.noteDao(),
        graphDao = database.graphDao(),
        syncCoordinator = syncCoordinator,
        appPreferences = appPreferences,
        appScope = appScope,
        dispatchers = dispatchers,
    )

    fun conflictsViewModel(vaultId: String): ConflictsViewModel = ConflictsViewModel(
        vaultId = vaultId,
        syncCoordinator = syncCoordinator,
        vaultMutations = vaultLockManager.mutations,
        dispatchers = dispatchers,
    )

    fun settingsViewModel(initialVaultId: String?): SettingsViewModel = SettingsViewModel(
        initialVaultId = initialVaultId,
        vaultRegistry = vaultRegistry,
        credentialsStore = credentialsStore,
        appPreferences = appPreferences,
        noteConfigStore = noteConfigStore,
        syncCoordinator = syncCoordinator,
        vaultIndexer = vaultIndexer,
        gitClient = gitClient,
        lockManager = vaultLockManager,
        dispatchers = dispatchers,
    )

    fun gitHistoryViewModel(vaultId: String): GitHistoryViewModel = GitHistoryViewModel(
        vaultId = vaultId,
        vaultRegistry = vaultRegistry,
        gitClient = gitClient,
    )
}
