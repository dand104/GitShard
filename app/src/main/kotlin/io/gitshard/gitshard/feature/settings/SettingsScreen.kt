package io.gitshard.gitshard.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.gitshard.gitshard.data.prefs.AppSettings
import io.gitshard.gitshard.data.prefs.NewFileLocation
import io.gitshard.gitshard.data.prefs.ThemeMode
import io.gitshard.gitshard.ui.components.GitShardIcons

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onVaultDeleted: (hasRemainingVaults: Boolean) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = state.isDeletingVault) {}

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is SettingsEvent.ShowMessage -> snackbarHostState.showSnackbar(event.message)
                is SettingsEvent.VaultDeleted -> onVaultDeleted(event.hasRemainingVaults)
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
            )
        },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        enabled = !state.isDeletingVault,
                    ) {
                        Icon(GitShardIcons.ArrowBack, contentDescription = "Back")
                    }
                },
                title = { Text("Settings", style = MaterialTheme.typography.titleLarge) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        if (state.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                LoadingIndicator(modifier = Modifier.align(Alignment.Center))
            }
            return@Scaffold
        }

        val fieldShape = RoundedCornerShape(14.dp)
        val anyVaultActionBusy = state.isDeletingVault

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (state.vaultId != null) {
                SettingsSectionCard(title = "Vault & Git") {
                    OutlinedTextField(
                        value = state.vaultName,
                        onValueChange = viewModel::updateVaultName,
                        label = { Text("Vault name") },
                        singleLine = true,
                        enabled = !anyVaultActionBusy && !state.isSavingVault,
                        shape = fieldShape,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Words,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.remoteUrl,
                        onValueChange = viewModel::updateRemoteUrl,
                        label = { Text("Remote URL") },
                        placeholder = { Text("https://github.com/user/vault.git") },
                        supportingText = { Text("Leave blank for local-only vault") },
                        singleLine = true,
                        enabled = !anyVaultActionBusy && !state.isSavingVault,
                        shape = fieldShape,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.defaultBranch,
                        onValueChange = viewModel::updateDefaultBranch,
                        label = { Text("Default branch") },
                        placeholder = { Text("main") },
                        singleLine = true,
                        enabled = !anyVaultActionBusy && !state.isSavingVault,
                        shape = fieldShape,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = state.authorName,
                            onValueChange = viewModel::updateAuthorName,
                            label = { Text("Author name") },
                            singleLine = true,
                            enabled = !anyVaultActionBusy && !state.isSavingVault,
                            shape = fieldShape,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = state.authorEmail,
                            onValueChange = viewModel::updateAuthorEmail,
                            label = { Text("Author email") },
                            singleLine = true,
                            enabled = !anyVaultActionBusy && !state.isSavingVault,
                            shape = fieldShape,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Email,
                                imeAction = ImeAction.Done,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                    }

                    InlineErrorBanner(state.vaultErrorMessage)

                    Button(
                        onClick = viewModel::saveVaultSettings,
                        enabled = !anyVaultActionBusy && !state.isSavingVault,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (state.isSavingVault) {
                            LoadingIndicator(
                                modifier = Modifier.size(20.dp),
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Text("Save vault settings")
                        }
                    }
                }

                SettingsSectionCard(title = "Git credentials") {
                    if (state.credentialsDecryptionFailed) {
                        InlineErrorBanner(
                            "Stored credentials could not be decrypted by Keystore. Enter a new token below.",
                        )
                    } else {
                        Text(
                            text = if (state.hasSavedCredentials) {
                                "Access token is stored encrypted for this vault."
                            } else {
                                "No access token saved."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    OutlinedTextField(
                        value = state.username,
                        onValueChange = viewModel::updateUsername,
                        label = { Text("Username") },
                        placeholder = { Text("git") },
                        singleLine = true,
                        enabled = !anyVaultActionBusy && !state.isSavingCredentials,
                        shape = fieldShape,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedSecureTextField(
                        state = viewModel.tokenState,
                        label = {
                            Text(
                                if (state.hasSavedCredentials) {
                                    "New access token (replaces current)"
                                } else {
                                    "Access token"
                                },
                            )
                        },
                        enabled = !anyVaultActionBusy && !state.isSavingCredentials,
                        shape = fieldShape,
                        textObfuscationMode = TextObfuscationMode.Hidden,
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        onKeyboardAction = { viewModel.saveCredentials() },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    InlineErrorBanner(state.credentialsErrorMessage)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = viewModel::saveCredentials,
                            enabled = !anyVaultActionBusy && !state.isSavingCredentials,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (state.isSavingCredentials) {
                                LoadingIndicator(
                                    modifier = Modifier.size(20.dp),
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Text("Save token")
                            }
                        }
                        if (state.hasSavedCredentials || state.credentialsDecryptionFailed) {
                            OutlinedButton(
                                onClick = viewModel::clearCredentials,
                                enabled = !anyVaultActionBusy && !state.isSavingCredentials,
                            ) {
                                Text("Clear")
                            }
                        }
                    }
                }

                SettingsSectionCard(title = "Vault preferences (.obsidian)") {
                    Text(
                        text = "New note location",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    ) {
                        ToggleButton(
                            checked = state.newFileLocation == NewFileLocation.ROOT,
                            onCheckedChange = { if (it) viewModel.updateNewFileLocation(NewFileLocation.ROOT) },
                            enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                            shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text("Root") }
                        ToggleButton(
                            checked = state.newFileLocation == NewFileLocation.CURRENT,
                            onCheckedChange = { if (it) viewModel.updateNewFileLocation(NewFileLocation.CURRENT) },
                            enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                            shapes = ButtonGroupDefaults.connectedMiddleButtonShapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text("Current") }
                        ToggleButton(
                            checked = state.newFileLocation == NewFileLocation.FOLDER,
                            onCheckedChange = { if (it) viewModel.updateNewFileLocation(NewFileLocation.FOLDER) },
                            enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                            shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text("Folder") }
                    }

                    AnimatedVisibility(visible = state.newFileLocation == NewFileLocation.FOLDER) {
                        OutlinedTextField(
                            value = state.newFileFolderPath,
                            onValueChange = viewModel::updateNewFileFolderPath,
                            label = { Text("New note folder") },
                            placeholder = { Text("Inbox") },
                            singleLine = true,
                            enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                            shape = fieldShape,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    OutlinedTextField(
                        value = state.dailyFolder,
                        onValueChange = viewModel::updateDailyFolder,
                        label = { Text("Daily notes folder") },
                        placeholder = { Text("Daily") },
                        singleLine = true,
                        enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                        shape = fieldShape,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.dailyFormat,
                        onValueChange = viewModel::updateDailyFormat,
                        label = { Text("Daily note date format") },
                        placeholder = { Text("YYYY-MM-DD") },
                        supportingText = {
                            val preview = state.dailyFormatPreview
                            Text(if (preview != null) "Preview: $preview.md" else "Invalid Moment.js pattern")
                        },
                        singleLine = true,
                        enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                        shape = fieldShape,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.dailyTemplate,
                        onValueChange = viewModel::updateDailyTemplate,
                        label = { Text("Daily note template") },
                        placeholder = { Text("Templates/Daily") },
                        singleLine = true,
                        enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                        shape = fieldShape,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.templatesFolder,
                        onValueChange = viewModel::updateTemplatesFolder,
                        label = { Text("Templates folder") },
                        placeholder = { Text("Templates") },
                        singleLine = true,
                        enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                        shape = fieldShape,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = state.templatesDateFormat,
                            onValueChange = viewModel::updateTemplatesDateFormat,
                            label = { Text("Date format") },
                            singleLine = true,
                            enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                            shape = fieldShape,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = state.templatesTimeFormat,
                            onValueChange = viewModel::updateTemplatesTimeFormat,
                            label = { Text("Time format") },
                            singleLine = true,
                            enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                            shape = fieldShape,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    SwitchRow(
                        title = "Show unsupported files",
                        subtitle = "Display non-Markdown files outside standard media formats",
                        checked = state.showUnsupportedFiles,
                        enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                        onCheckedChange = viewModel::updateShowUnsupportedFiles,
                    )

                    InlineErrorBanner(state.obsidianErrorMessage)

                    Button(
                        onClick = viewModel::saveObsidianConfig,
                        enabled = !anyVaultActionBusy && !state.isSavingObsidianConfig,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (state.isSavingObsidianConfig) {
                            LoadingIndicator(
                                modifier = Modifier.size(20.dp),
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Text("Save vault preferences")
                        }
                    }
                }
            }

            SettingsSectionCard(title = "Sync") {
                val settings = state.appSettings
                SwitchRow(
                    title = "Auto-sync",
                    subtitle = "Automatically commit and sync edits in the background",
                    checked = settings.autoSyncEnabled,
                    onCheckedChange = viewModel::setAutoSyncEnabled,
                )
                SwitchRow(
                    title = "Sync on metered network",
                    subtitle = "Allow background sync over cellular data",
                    checked = settings.syncOnMeteredNetwork,
                    onCheckedChange = viewModel::setSyncOnMeteredNetwork,
                )

                Text(
                    text = "Background sync interval",
                    style = MaterialTheme.typography.labelLarge,
                )
                val intervalOptions = listOf(15 to "15m", 30 to "30m", 60 to "1h", 180 to "3h")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                ) {
                    intervalOptions.forEachIndexed { index, (minutes, label) ->
                        ToggleButton(
                            checked = settings.syncIntervalMinutes == minutes,
                            onCheckedChange = { if (it) viewModel.setSyncIntervalMinutes(minutes) },
                            enabled = settings.autoSyncEnabled,
                            shapes = when (index) {
                                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                intervalOptions.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(label)
                        }
                    }
                }

                Text(
                    text = "Edit sync debounce",
                    style = MaterialTheme.typography.labelLarge,
                )
                val debounceOptions = listOf(2_000L to "2s", 5_000L to "5s", 10_000L to "10s", 30_000L to "30s")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                ) {
                    debounceOptions.forEachIndexed { index, (millis, label) ->
                        ToggleButton(
                            checked = settings.syncDebounceMillis == millis,
                            onCheckedChange = { if (it) viewModel.setSyncDebounceMillis(millis) },
                            enabled = settings.autoSyncEnabled,
                            shapes = when (index) {
                                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                debounceOptions.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(label)
                        }
                    }
                }
            }

            SettingsSectionCard(title = "Appearance & editor") {
                val settings = state.appSettings
                Text(
                    text = "Theme",
                    style = MaterialTheme.typography.labelLarge,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                ) {
                    ToggleButton(
                        checked = settings.themeMode == ThemeMode.SYSTEM,
                        onCheckedChange = { if (it) viewModel.setThemeMode(ThemeMode.SYSTEM) },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        modifier = Modifier.weight(1f),
                    ) { Text("System") }
                    ToggleButton(
                        checked = settings.themeMode == ThemeMode.LIGHT,
                        onCheckedChange = { if (it) viewModel.setThemeMode(ThemeMode.LIGHT) },
                        shapes = ButtonGroupDefaults.connectedMiddleButtonShapes(),
                        modifier = Modifier.weight(1f),
                    ) { Text("Light") }
                    ToggleButton(
                        checked = settings.themeMode == ThemeMode.DARK,
                        onCheckedChange = { if (it) viewModel.setThemeMode(ThemeMode.DARK) },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        modifier = Modifier.weight(1f),
                    ) { Text("Dark") }
                }

                SwitchRow(
                    title = "Dynamic color",
                    subtitle = "Match wallpaper palette",
                    checked = settings.dynamicColor,
                    onCheckedChange = viewModel::setDynamicColor,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Editor font size", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "${settings.editorFontSizeSp} sp",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.stepEditorFontSize(-1) },
                            enabled = settings.editorFontSizeSp > AppSettings.MIN_FONT_SIZE_SP,
                        ) {
                            Text("-")
                        }
                        OutlinedButton(
                            onClick = { viewModel.stepEditorFontSize(1) },
                            enabled = settings.editorFontSizeSp < AppSettings.MAX_FONT_SIZE_SP,
                        ) {
                            Text("+")
                        }
                    }
                }

                SwitchRow(
                    title = "Monospace font",
                    subtitle = "Use fixed-width font in editor",
                    checked = settings.editorMonospace,
                    onCheckedChange = viewModel::setEditorMonospace,
                )
            }

            if (state.vaultId != null) {
                SettingsSectionCard(title = "Danger zone") {
                    Text(
                        text = "Deletes the local vault directory, search index, and stored credentials from this device. Remote repository data is untouched.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = { showDeleteConfirm = true },
                        enabled = !state.isDeletingVault,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (state.isDeletingVault) {
                            LoadingIndicator(modifier = Modifier.size(20.dp))
                        } else {
                            Text(
                                text = "Delete vault",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Delete vault?") },
            text = {
                Text("“${state.vaultName}” and all local files inside it will be permanently deleted from this device.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteVault()
                    },
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            content()
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

@Composable
private fun InlineErrorBanner(message: String?) {
    AnimatedVisibility(
        visible = message != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = GitShardIcons.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = message.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
