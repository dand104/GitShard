package io.gitshard.gitshard.feature.settings

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.data.VaultIndexer
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.AppSettings
import io.gitshard.gitshard.data.prefs.CredentialsReadResult
import io.gitshard.gitshard.data.prefs.CredentialsStore
import io.gitshard.gitshard.data.prefs.DailyNotesConfig
import io.gitshard.gitshard.data.prefs.NewFileLocation
import io.gitshard.gitshard.data.prefs.NoteConfigStore
import io.gitshard.gitshard.data.prefs.TemplatesConfig
import io.gitshard.gitshard.data.prefs.ThemeMode
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.data.sync.VaultSyncCoordinator
import io.gitshard.gitshard.git.GitAuthor
import io.gitshard.gitshard.git.GitClient
import io.gitshard.gitshard.git.GitCredentials
import io.gitshard.gitshard.git.GitRemoteUrlValidator
import io.gitshard.gitshard.markdown.TemplateExpander
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Clock
import java.time.ZonedDateTime

data class SettingsUiState(
    val isLoading: Boolean = true,
    val vaultId: String? = null,
    val vaultName: String = "",
    val remoteUrl: String = "",
    val defaultBranch: String = "main",
    val authorName: String = "",
    val authorEmail: String = "",
    val username: String = "git",
    val hasSavedCredentials: Boolean = false,
    val credentialsDecryptionFailed: Boolean = false,
    val dailyFolder: String = "",
    val dailyFormat: String = DailyNotesConfig.DEFAULT_FORMAT,
    val dailyFormatPreview: String? = null,
    val dailyTemplate: String = "",
    val templatesFolder: String = "",
    val templatesDateFormat: String = TemplatesConfig.DEFAULT_DATE_FORMAT,
    val templatesTimeFormat: String = TemplatesConfig.DEFAULT_TIME_FORMAT,
    val newFileLocation: NewFileLocation = NewFileLocation.ROOT,
    val newFileFolderPath: String = "",
    val showUnsupportedFiles: Boolean = false,
    val appSettings: AppSettings = AppSettings(),
    val vaultErrorMessage: String? = null,
    val credentialsErrorMessage: String? = null,
    val obsidianErrorMessage: String? = null,
    val isSavingVault: Boolean = false,
    val isSavingCredentials: Boolean = false,
    val isSavingObsidianConfig: Boolean = false,
    val isDeletingVault: Boolean = false,
)

sealed interface SettingsEvent {
    data class ShowMessage(val message: String) : SettingsEvent
    data class VaultDeleted(val hasRemainingVaults: Boolean) : SettingsEvent
}

class SettingsViewModel internal constructor(
    private val initialVaultId: String?,
    private val vaultRegistry: VaultRegistryStore,
    private val credentialsStore: CredentialsStore,
    private val appPreferences: AppPreferences,
    private val noteConfigStore: NoteConfigStore,
    private val clearSyncState: suspend (vaultId: String) -> Unit,
    private val updateRemoteConfig: suspend (vaultId: String, remoteUrl: String?, defaultBranch: String) -> Unit,
    private val clearVaultIndex: suspend (vaultId: String) -> Unit,
    private val releaseGitLock: suspend (repoDir: File) -> Unit,
    private val releaseWorkTreeLock: suspend (vaultId: String) -> Unit,
    private val dispatchers: AppDispatchers = AppDispatchers(),
    private val clock: Clock = Clock.systemDefaultZone(),
    private val templateExpander: TemplateExpander = TemplateExpander(clock = clock),
) : ViewModel() {

    constructor(
        initialVaultId: String?,
        vaultRegistry: VaultRegistryStore,
        credentialsStore: CredentialsStore,
        appPreferences: AppPreferences,
        noteConfigStore: NoteConfigStore,
        syncCoordinator: VaultSyncCoordinator,
        vaultIndexer: VaultIndexer,
        gitClient: GitClient,
        lockManager: VaultLockManager,
        dispatchers: AppDispatchers = AppDispatchers(),
        clock: Clock = Clock.systemDefaultZone(),
    ) : this(
        initialVaultId = initialVaultId,
        vaultRegistry = vaultRegistry,
        credentialsStore = credentialsStore,
        appPreferences = appPreferences,
        noteConfigStore = noteConfigStore,
        clearSyncState = syncCoordinator::clearVaultState,
        updateRemoteConfig = syncCoordinator::updateRemoteConfig,
        clearVaultIndex = vaultIndexer::clearVaultIndex,
        releaseGitLock = gitClient::releaseLock,
        releaseWorkTreeLock = lockManager::release,
        dispatchers = dispatchers,
        clock = clock,
    )

    val tokenState = TextFieldState()

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private val _events = Channel<SettingsEvent>(Channel.BUFFERED)
    val events: Flow<SettingsEvent> = _events.receiveAsFlow()

    @Volatile
    private var loadedVault: VaultConfig? = null

    init {
        viewModelScope.launch {
            appPreferences.settings.collect { settings ->
                _uiState.update { it.copy(appSettings = settings) }
            }
        }
        viewModelScope.launch {
            snapshotFlow { tokenState.text.toString() }
                .drop(1)
                .collect {
                    _uiState.update { it.copy(credentialsErrorMessage = null) }
                }
        }
        loadInitial()
    }

    fun updateVaultName(value: String) {
        _uiState.update { it.copy(vaultName = value, vaultErrorMessage = null) }
    }

    fun updateRemoteUrl(value: String) {
        _uiState.update { it.copy(remoteUrl = value, vaultErrorMessage = null) }
    }

    fun updateDefaultBranch(value: String) {
        _uiState.update { it.copy(defaultBranch = value, vaultErrorMessage = null) }
    }

    fun updateAuthorName(value: String) {
        _uiState.update { it.copy(authorName = value, vaultErrorMessage = null) }
    }

    fun updateAuthorEmail(value: String) {
        _uiState.update { it.copy(authorEmail = value, vaultErrorMessage = null) }
    }

    fun updateUsername(value: String) {
        _uiState.update { it.copy(username = value, credentialsErrorMessage = null) }
    }

    fun updateDailyFolder(value: String) {
        _uiState.update { it.copy(dailyFolder = value, obsidianErrorMessage = null) }
    }

    fun updateDailyFormat(value: String) {
        val preview = formatDailyPreview(value)
        _uiState.update {
            it.copy(
                dailyFormat = value,
                dailyFormatPreview = preview,
                obsidianErrorMessage = null,
            )
        }
    }

    fun updateDailyTemplate(value: String) {
        _uiState.update { it.copy(dailyTemplate = value, obsidianErrorMessage = null) }
    }

    fun updateTemplatesFolder(value: String) {
        _uiState.update { it.copy(templatesFolder = value, obsidianErrorMessage = null) }
    }

    fun updateTemplatesDateFormat(value: String) {
        _uiState.update { it.copy(templatesDateFormat = value, obsidianErrorMessage = null) }
    }

    fun updateTemplatesTimeFormat(value: String) {
        _uiState.update { it.copy(templatesTimeFormat = value, obsidianErrorMessage = null) }
    }

    fun updateNewFileLocation(location: NewFileLocation) {
        _uiState.update { it.copy(newFileLocation = location, obsidianErrorMessage = null) }
    }

    fun updateNewFileFolderPath(value: String) {
        _uiState.update { it.copy(newFileFolderPath = value, obsidianErrorMessage = null) }
    }

    fun updateShowUnsupportedFiles(enabled: Boolean) {
        _uiState.update { it.copy(showUnsupportedFiles = enabled, obsidianErrorMessage = null) }
    }

    fun saveVaultSettings() {
        val vault = loadedVault ?: return
        val state = _uiState.value
        if (state.isSavingVault || state.isDeletingVault) return

        val normalizedRemote = state.remoteUrl.trim().takeIf { it.isNotEmpty() }
        if (normalizedRemote != null) {
            val urlError = GitRemoteUrlValidator.validate(normalizedRemote)
            if (urlError != null) {
                _uiState.update { it.copy(vaultErrorMessage = urlError) }
                return
            }
        }

        val normalizedName = state.vaultName.trim().ifEmpty { vault.name }
        val normalizedBranch = state.defaultBranch.trim().ifEmpty { "main" }
        val normalizedAuthorName = state.authorName.trim().ifEmpty { GitAuthor.DEFAULT.name }
        val normalizedAuthorEmail = state.authorEmail.trim().ifEmpty { GitAuthor.DEFAULT.email }
        val remoteChanged = normalizedRemote != vault.remoteUrl || normalizedBranch != vault.defaultBranch

        _uiState.update { it.copy(isSavingVault = true, vaultErrorMessage = null) }
        viewModelScope.launch {
            try {
                if (remoteChanged) {
                    updateRemoteConfig(vault.id, normalizedRemote, normalizedBranch)
                }
                val updated = vault.copy(
                    name = normalizedName,
                    remoteUrl = normalizedRemote,
                    defaultBranch = normalizedBranch,
                    authorName = normalizedAuthorName,
                    authorEmail = normalizedAuthorEmail,
                )
                vaultRegistry.upsert(updated)
                val persisted = vaultRegistry.getVault(vault.id) ?: updated
                loadedVault = persisted
                _uiState.update {
                    it.copy(
                        isSavingVault = false,
                        vaultName = persisted.name,
                        remoteUrl = persisted.remoteUrl.orEmpty(),
                        defaultBranch = persisted.defaultBranch,
                        authorName = persisted.authorName,
                        authorEmail = persisted.authorEmail,
                    )
                }
                _events.trySend(SettingsEvent.ShowMessage("Vault settings saved"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSavingVault = false,
                        vaultErrorMessage = e.readableMessage("Failed to save vault settings"),
                    )
                }
            }
        }
    }

    fun saveCredentials() {
        val vault = loadedVault ?: return
        val state = _uiState.value
        if (state.isSavingCredentials || state.isDeletingVault) return

        val token = tokenState.text.toString().trim()
        if (token.isEmpty()) {
            _uiState.update { it.copy(credentialsErrorMessage = "Enter an access token") }
            return
        }
        val username = state.username.trim().ifEmpty { "git" }

        _uiState.update { it.copy(isSavingCredentials = true, credentialsErrorMessage = null) }
        viewModelScope.launch {
            try {
                credentialsStore.save(
                    vaultId = vault.id,
                    credentials = GitCredentials.HttpsToken(token = token, username = username),
                )
                tokenState.edit { replace(0, length, "") }
                _uiState.update {
                    it.copy(
                        isSavingCredentials = false,
                        username = username,
                        hasSavedCredentials = true,
                        credentialsDecryptionFailed = false,
                    )
                }
                _events.trySend(SettingsEvent.ShowMessage("Credentials saved"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSavingCredentials = false,
                        credentialsErrorMessage = e.readableMessage("Failed to save credentials"),
                    )
                }
            }
        }
    }

    fun clearCredentials() {
        val vault = loadedVault ?: return
        val state = _uiState.value
        if (state.isSavingCredentials || state.isDeletingVault) return

        _uiState.update { it.copy(isSavingCredentials = true, credentialsErrorMessage = null) }
        viewModelScope.launch {
            try {
                credentialsStore.clear(vault.id)
                tokenState.edit { replace(0, length, "") }
                _uiState.update {
                    it.copy(
                        isSavingCredentials = false,
                        hasSavedCredentials = false,
                        credentialsDecryptionFailed = false,
                    )
                }
                _events.trySend(SettingsEvent.ShowMessage("Credentials cleared"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSavingCredentials = false,
                        credentialsErrorMessage = e.readableMessage("Failed to clear credentials"),
                    )
                }
            }
        }
    }

    fun saveObsidianConfig() {
        val vault = loadedVault ?: return
        val state = _uiState.value
        if (state.isSavingObsidianConfig || state.isDeletingVault) return

        val dailyFolder = normalizeRelativeFolder(state.dailyFolder)
        val dailyFormat = state.dailyFormat.trim().ifEmpty { DailyNotesConfig.DEFAULT_FORMAT }
        val dailyTemplate = state.dailyTemplate.trim()
        val templatesFolder = normalizeRelativeFolder(state.templatesFolder)
        val templatesDateFormat = state.templatesDateFormat.trim().ifEmpty { TemplatesConfig.DEFAULT_DATE_FORMAT }
        val templatesTimeFormat = state.templatesTimeFormat.trim().ifEmpty { TemplatesConfig.DEFAULT_TIME_FORMAT }
        val newFileFolderPath = normalizeRelativeFolder(state.newFileFolderPath)

        val now = ZonedDateTime.now(clock)
        val dailyPreview = templateExpander.formatDate(now, dailyFormat)
        if (dailyPreview == null) {
            _uiState.update { it.copy(obsidianErrorMessage = "Invalid daily note date format") }
            return
        }
        if (templateExpander.formatDate(now, templatesDateFormat) == null) {
            _uiState.update { it.copy(obsidianErrorMessage = "Invalid template date format") }
            return
        }
        if (templateExpander.formatDate(now, templatesTimeFormat) == null) {
            _uiState.update { it.copy(obsidianErrorMessage = "Invalid template time format") }
            return
        }

        _uiState.update { it.copy(isSavingObsidianConfig = true, obsidianErrorMessage = null) }
        viewModelScope.launch {
            try {
                noteConfigStore.updateAppConfig(vault.id, vault.rootDir) {
                    it.copy(
                        newFileLocation = state.newFileLocation,
                        newFileFolderPath = newFileFolderPath,
                        showUnsupportedFiles = state.showUnsupportedFiles,
                    )
                }
                noteConfigStore.updateDailyNotesConfig(vault.id, vault.rootDir) {
                    it.copy(
                        folder = dailyFolder,
                        format = dailyFormat,
                        template = dailyTemplate,
                    )
                }
                noteConfigStore.updateTemplatesConfig(vault.id, vault.rootDir) {
                    it.copy(
                        folder = templatesFolder,
                        dateFormat = templatesDateFormat,
                        timeFormat = templatesTimeFormat,
                    )
                }
                _uiState.update {
                    it.copy(
                        isSavingObsidianConfig = false,
                        dailyFolder = dailyFolder,
                        dailyFormat = dailyFormat,
                        dailyFormatPreview = dailyPreview,
                        dailyTemplate = dailyTemplate,
                        templatesFolder = templatesFolder,
                        templatesDateFormat = templatesDateFormat,
                        templatesTimeFormat = templatesTimeFormat,
                        newFileFolderPath = newFileFolderPath,
                    )
                }
                _events.trySend(SettingsEvent.ShowMessage("Vault preferences saved"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSavingObsidianConfig = false,
                        obsidianErrorMessage = e.readableMessage("Failed to update .obsidian config"),
                    )
                }
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { appPreferences.setThemeMode(mode) }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setDynamicColor(enabled) }
    }

    fun stepEditorFontSize(delta: Int) {
        val current = _uiState.value.appSettings.editorFontSizeSp
        val next = (current + delta).coerceIn(AppSettings.MIN_FONT_SIZE_SP, AppSettings.MAX_FONT_SIZE_SP)
        if (next == current) return
        viewModelScope.launch { appPreferences.setEditorFontSizeSp(next) }
    }

    fun setEditorMonospace(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setEditorMonospace(enabled) }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setAutoSyncEnabled(enabled) }
    }

    fun setSyncIntervalMinutes(minutes: Int) {
        viewModelScope.launch { appPreferences.setSyncIntervalMinutes(minutes) }
    }

    fun setSessionSyncIntervalMinutes(minutes: Int) {
        viewModelScope.launch { appPreferences.setSessionSyncIntervalMinutes(minutes) }
    }

    fun setSyncOnMeteredNetwork(allowed: Boolean) {
        viewModelScope.launch { appPreferences.setSyncOnMeteredNetwork(allowed) }
    }

    fun deleteVault() {
        val vault = loadedVault ?: return
        val state = _uiState.value
        if (state.isDeletingVault || state.isSavingVault) return

        _uiState.update { it.copy(isDeletingVault = true) }
        viewModelScope.launch {
            try {
                val hasRemaining = withContext(NonCancellable) {
                    vaultRegistry.remove(vault.id)
                    clearSyncState(vault.id)
                    credentialsStore.clear(vault.id)
                    clearVaultIndex(vault.id)
                    withContext(dispatchers.io) {
                        vault.rootDir.deleteRecursively()
                    }
                    releaseGitLock(vault.rootDir)
                    releaseWorkTreeLock(vault.id)
                    vaultRegistry.getActiveVault() != null
                }
                loadedVault = null
                _events.trySend(SettingsEvent.VaultDeleted(hasRemainingVaults = hasRemaining))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(isDeletingVault = false) }
                _events.trySend(SettingsEvent.ShowMessage(e.readableMessage("Failed to delete vault")))
            }
        }
    }

    private fun loadInitial() {
        viewModelScope.launch {
            val vault = initialVaultId?.let { vaultRegistry.getVault(it) } ?: vaultRegistry.getActiveVault()
            loadedVault = vault
            if (vault == null) {
                _uiState.update { it.copy(isLoading = false, vaultId = null) }
                return@launch
            }

            val credsResult = credentialsStore.read(vault.id)
            var username = "git"
            var hasCreds = false
            var decryptionFailed = false
            when (credsResult) {
                is CredentialsReadResult.Available -> {
                    when (val creds = credsResult.credentials) {
                        is GitCredentials.HttpsToken -> {
                            username = creds.username
                            hasCreds = true
                        }
                        is GitCredentials.HttpsPassword -> {
                            username = creds.username
                            hasCreds = true
                        }
                        is GitCredentials.SshKey -> {
                            hasCreds = true
                        }
                        GitCredentials.None -> Unit
                    }
                }
                CredentialsReadResult.Empty -> Unit
                is CredentialsReadResult.DecryptionFailed -> {
                    decryptionFailed = true
                }
            }

            val appCfg = noteConfigStore.readAppConfig(vault.rootDir)
            val dailyCfg = noteConfigStore.readDailyNotesConfig(vault.rootDir)
            val templatesCfg = noteConfigStore.readTemplatesConfig(vault.rootDir)
            val preview = formatDailyPreview(dailyCfg.format)

            _uiState.update {
                it.copy(
                    isLoading = false,
                    vaultId = vault.id,
                    vaultName = vault.name,
                    remoteUrl = vault.remoteUrl.orEmpty(),
                    defaultBranch = vault.defaultBranch,
                    authorName = vault.authorName,
                    authorEmail = vault.authorEmail,
                    username = username,
                    hasSavedCredentials = hasCreds,
                    credentialsDecryptionFailed = decryptionFailed,
                    dailyFolder = dailyCfg.folder,
                    dailyFormat = dailyCfg.format,
                    dailyFormatPreview = preview,
                    dailyTemplate = dailyCfg.template,
                    templatesFolder = templatesCfg.folder,
                    templatesDateFormat = templatesCfg.dateFormat,
                    templatesTimeFormat = templatesCfg.timeFormat,
                    newFileLocation = appCfg.newFileLocation,
                    newFileFolderPath = appCfg.newFileFolderPath,
                    showUnsupportedFiles = appCfg.showUnsupportedFiles,
                )
            }
        }
    }

    private fun formatDailyPreview(pattern: String): String? {
        val effective = pattern.trim().ifEmpty { DailyNotesConfig.DEFAULT_FORMAT }
        return templateExpander.formatDate(ZonedDateTime.now(clock), effective)
    }

    private fun normalizeRelativeFolder(raw: String): String =
        raw.replace('\\', '/').trim().trim('/')

    private fun Throwable.readableMessage(fallback: String): String =
        generateSequence(this) { it.cause }
            .firstNotNullOfOrNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
            ?: fallback
}
