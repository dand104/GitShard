package io.gitshard.gitshard.feature.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.sync.VaultSyncState
import io.gitshard.gitshard.git.GitErrorKind
import io.gitshard.gitshard.git.SyncResult
import io.gitshard.gitshard.ui.components.DateFormatters
import io.gitshard.gitshard.ui.components.GitShardIcons
import io.gitshard.gitshard.ui.components.StatusBanner

@Composable
internal fun NameInputDialog(
    title: String,
    initialValue: String,
    placeholder: String,
    confirmLabel: String,
    confirmEnabled: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by rememberSaveable(initialValue) { mutableStateOf(initialValue) }
    val canConfirm = confirmEnabled && text.trim().isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(placeholder) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { if (canConfirm) onConfirm(text) },
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }, enabled = canConfirm) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
internal fun DeleteNoteDialog(
    noteTitle: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete permanently?") },
        text = { Text("“$noteTitle” will be permanently removed from this vault.") },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
internal fun NoteActionsSheet(
    note: NoteEntity,
    isFavorite: Boolean,
    isInArchive: Boolean,
    onDismiss: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRename: () -> Unit,
    onArchive: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Text(
                text = note.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            if (isInArchive) {
                ListItem(
                    leadingContent = { Icon(GitShardIcons.Unarchive, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(onClick = onRestore),
                ) { Text("Restore") }
                ListItem(
                    leadingContent = {
                        Icon(
                            imageVector = GitShardIcons.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(onClick = onDelete),
                ) { Text("Delete permanently", color = MaterialTheme.colorScheme.error) }
            } else {
                ListItem(
                    leadingContent = {
                        Icon(
                            imageVector = if (isFavorite) GitShardIcons.Star else GitShardIcons.StarOutline,
                            contentDescription = null,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(onClick = onToggleFavorite),
                ) { Text(if (isFavorite) "Remove from favorites" else "Add to favorites") }
                ListItem(
                    leadingContent = { Icon(GitShardIcons.Edit, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(onClick = onRename),
                ) { Text("Rename") }
                ListItem(
                    leadingContent = { Icon(GitShardIcons.Archive, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable(onClick = onArchive),
                ) { Text("Archive") }
            }
        }
    }
}

@Composable
internal fun VaultSwitcherSheet(
    vaults: List<VaultConfig>,
    activeVaultId: String?,
    onDismiss: () -> Unit,
    onSelectVault: (String) -> Unit,
    onAddVault: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Text(
                text = "Vaults",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            vaults.forEach { vault ->
                val isSelected = vault.id == activeVaultId
                ListItem(
                    supportingContent = vault.remoteUrl?.let { url ->
                        { Text(url, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    },
                    trailingContent = if (isSelected) {
                        {
                            Icon(
                                imageVector = GitShardIcons.Check,
                                contentDescription = "Active",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else {
                        null
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { onSelectVault(vault.id) },
                ) {
                    Text(vault.name)
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            ListItem(
                leadingContent = { Icon(GitShardIcons.Add, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClick = onAddVault),
            ) {
                Text("Add or clone vault")
            }
        }
    }
}

@Composable
internal fun SyncStatusSheet(
    vault: VaultConfig,
    syncState: VaultSyncState,
    lastSyncedAtEpochMillis: Long?,
    hasPendingChanges: Boolean,
    onDismiss: () -> Unit,
    onSyncNow: () -> Unit,
    onCommitWithMessage: () -> Unit,
    onClearLockAndRetry: () -> Unit,
    onResolveConflicts: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    val metaLine = remember(vault.defaultBranch, lastSyncedAtEpochMillis) {
        val last = lastSyncedAtEpochMillis?.let { " • ${DateFormatters.formatDateTime(it)}" }.orEmpty()
        "${vault.defaultBranch}$last"
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "Git & Sync", style = MaterialTheme.typography.titleLarge)
            Text(
                text = vault.remoteUrl ?: "Local repository",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = metaLine,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when (syncState) {
                is VaultSyncState.Failed -> {
                    StatusBanner(
                        message = syncState.message,
                        subtitle = DateFormatters.formatDateTime(syncState.atEpochMillis),
                    )
                    if (syncState.errorKind == GitErrorKind.LOCK) {
                        Button(
                            onClick = onClearLockAndRetry,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Clear stale lock & retry") }
                    } else {
                        Button(
                            onClick = onSyncNow,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Retry sync") }
                    }
                    if (vault.remoteUrl != null || syncState.errorKind == GitErrorKind.AUTH) {
                        OutlinedButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Credentials in Settings") }
                    }
                }

                is VaultSyncState.Conflicts -> {
                    StatusBanner(message = "${syncState.paths.size} file(s) with merge conflicts")
                    Button(
                        onClick = onResolveConflicts,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Resolve conflicts") }
                }

                else -> {
                    val summary = when (syncState) {
                        VaultSyncState.Idle -> if (hasPendingChanges) "Unsynced changes" else "Up to date"
                        is VaultSyncState.Syncing -> "Syncing (${syncState.phase.name.lowercase()})…"
                        is VaultSyncState.Synced if hasPendingChanges -> "Unsynced changes"
                        is VaultSyncState.Synced -> when (val r = syncState.result) {
                            SyncResult.UpToDate -> "Up to date"
                            is SyncResult.Synced -> buildString {
                                append("Synced")
                                if (r.pulledPaths.isNotEmpty()) append(" • ${r.pulledPaths.size} pulled")
                                if (r.pushed) append(" • pushed")
                            }
                            else -> "Synced"
                        }
                        else -> ""
                    }
                    Text(text = summary, style = MaterialTheme.typography.bodyMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onSyncNow,
                            enabled = syncState !is VaultSyncState.Syncing,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text("Sync now") }
                        OutlinedButton(
                            onClick = onCommitWithMessage,
                            enabled = syncState !is VaultSyncState.Syncing,
                            modifier = Modifier.weight(1f),
                        ) { Text("Commit…") }
                    }
                }
            }

            HorizontalDivider()
            ListItem(
                leadingContent = { Icon(GitShardIcons.History, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClick = onOpenHistory),
            ) { Text("Commit history") }
            ListItem(
                leadingContent = { Icon(GitShardIcons.Settings, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClick = onOpenSettings),
            ) { Text("Settings") }
        }
    }
}

@Composable
internal fun CommitMessageDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    NameInputDialog(
        title = "Commit & sync",
        initialValue = "",
        placeholder = "Commit message",
        confirmLabel = "Commit & sync",
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}
