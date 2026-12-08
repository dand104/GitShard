package io.gitshard.gitshard.feature.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.ui.components.GitShardIcons
import io.gitshard.gitshard.ui.components.SwipeRevealRow
import io.gitshard.gitshard.ui.components.groupedItemShape
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun FilesTab(
    state: WorkspaceUiState,
    onRefresh: () -> Unit,
    onCreateFolder: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onOpenNote: (NoteEntity) -> Unit,
    onToggleFavorite: (NoteEntity) -> Unit,
    onRenameNote: (NoteEntity) -> Unit,
    onArchiveNote: (NoteEntity) -> Unit,
    onRestoreNote: (NoteEntity) -> Unit,
    onDeleteNote: (NoteEntity) -> Unit,
    onOpenAttachment: (AttachmentRow) -> Unit,
) {
    val listState = rememberLazyListState()
    val pullState = rememberPullToRefreshState()
    var revealedKey by rememberSaveable { mutableStateOf<String?>(null) }

    val scrollContext = "${state.activeVault?.id.orEmpty()}\u0000${state.currentFolder}"
    var lastScrollContext by rememberSaveable { mutableStateOf(scrollContext) }

    LaunchedEffect(scrollContext) {
        if (!state.isInitialized) return@LaunchedEffect
        if (lastScrollContext != scrollContext) {
            lastScrollContext = scrollContext
            revealedKey = null
            listState.scrollToItem(0)
        }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress && revealedKey != null) {
            revealedKey = null
        }
    }

    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val isInitialLoading = !state.isInitialized ||
        (state.isIndexing && state.totalNoteCount == 0 && state.folders.isEmpty() && state.attachments.isEmpty())
    val isEmpty = state.folders.isEmpty() &&
        state.notes.isEmpty() &&
        state.attachments.isEmpty() &&
        state.favoriteNotes.isEmpty()

    PullToRefreshBox(
        isRefreshing = state.isPullRefreshing,
        onRefresh = onRefresh,
        state = pullState,
        indicator = {
            PullToRefreshDefaults.LoadingIndicator(
                state = pullState,
                isRefreshing = state.isPullRefreshing,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        when {
            isInitialLoading -> {
                LoadingIndicator(modifier = Modifier.align(Alignment.Center))
            }

            isEmpty -> {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (state.currentFolder.isNotEmpty()) {
                        FolderBreadcrumbs(
                            rootName = state.activeVault?.name ?: "Vault",
                            currentFolder = state.currentFolder,
                            onCreateFolder = if (state.isInArchive) null else onCreateFolder,
                            onSelectFolder = onOpenFolder,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = if (state.isInArchive) GitShardIcons.Archive else GitShardIcons.Note,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(40.dp),
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = when {
                                    state.isInArchive -> "Archive is empty"
                                    state.currentFolder.isEmpty() -> "No notes yet"
                                    else -> "Empty folder"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!state.isInArchive) {
                                Spacer(modifier = Modifier.height(16.dp))
                                FilledTonalButton(onClick = onCreateFolder) {
                                    Icon(GitShardIcons.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("New folder")
                                }
                            }
                        }
                    }
                }
            }

            else -> {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 6.dp,
                        bottom = navBarBottom + 116.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    if (state.currentFolder.isNotEmpty()) {
                        item(key = "breadcrumbs") {
                            FolderBreadcrumbs(
                                rootName = state.activeVault?.name ?: "Vault",
                                currentFolder = state.currentFolder,
                                onCreateFolder = if (state.isInArchive) null else onCreateFolder,
                                onSelectFolder = onOpenFolder,
                            )
                        }
                    }

                    if (state.currentFolder.isEmpty() && state.favoriteNotes.isNotEmpty()) {
                        item(key = "favorites_header") {
                            SectionLabel("Favorites")
                        }
                        itemsIndexed(
                            items = state.favoriteNotes,
                            key = { _, note -> "fav:${note.path}" },
                        ) { index, note ->
                            val rowKey = "fav:${note.path}"
                            SwipeableNoteRow(
                                note = note,
                                shape = groupedItemShape(index, state.favoriteNotes.size),
                                isFavorite = true,
                                isInArchive = false,
                                revealed = revealedKey == rowKey,
                                onRevealedChange = { open -> revealedKey = if (open) rowKey else null },
                                onClick = { onOpenNote(note) },
                                onToggleFavorite = {
                                    revealedKey = null
                                    onToggleFavorite(note)
                                },
                                onRename = {
                                    revealedKey = null
                                    onRenameNote(note)
                                },
                                onArchive = {
                                    revealedKey = null
                                    onArchiveNote(note)
                                },
                                onRestore = {},
                                onDelete = {},
                            )
                        }
                        item(key = "favorites_spacer") {
                            Spacer(modifier = Modifier.height(14.dp))
                        }
                    }

                    if (state.folders.isNotEmpty()) {
                        if (state.currentFolder.isEmpty()) {
                            item(key = "folders_header") {
                                SectionHeaderWithAction(
                                    title = "Folders",
                                    actionIcon = GitShardIcons.CreateNewFolder,
                                    actionDescription = "New folder",
                                    onAction = onCreateFolder,
                                )
                            }
                        }
                        itemsIndexed(
                            items = state.folders,
                            key = { _, folder -> "folder:${folder.fullPath}" },
                        ) { index, folder ->
                            FolderListRow(
                                folder = folder,
                                shape = groupedItemShape(index, state.folders.size),
                                onClick = { onOpenFolder(folder.fullPath) },
                            )
                        }
                    }

                    if (state.folders.isNotEmpty() && (state.notes.isNotEmpty() || state.attachments.isNotEmpty())) {
                        item(key = "folder_note_spacer") {
                            Spacer(modifier = Modifier.height(14.dp))
                        }
                    }

                    if (state.notes.isNotEmpty()) {
                        if (state.currentFolder.isEmpty() && state.folders.isEmpty()) {
                            item(key = "notes_header") {
                                SectionHeaderWithAction(
                                    title = "Notes",
                                    actionIcon = GitShardIcons.CreateNewFolder,
                                    actionDescription = "New folder",
                                    onAction = onCreateFolder,
                                )
                            }
                        }
                        itemsIndexed(
                            items = state.notes,
                            key = { _, note -> "note:${note.path}" },
                        ) { index, note ->
                            val rowKey = "note:${note.path}"
                            SwipeableNoteRow(
                                note = note,
                                shape = groupedItemShape(index, state.notes.size),
                                isFavorite = note.path in state.favoritePaths,
                                isInArchive = state.isInArchive,
                                revealed = revealedKey == rowKey,
                                onRevealedChange = { open -> revealedKey = if (open) rowKey else null },
                                onClick = { onOpenNote(note) },
                                onToggleFavorite = {
                                    revealedKey = null
                                    onToggleFavorite(note)
                                },
                                onRename = {
                                    revealedKey = null
                                    onRenameNote(note)
                                },
                                onArchive = {
                                    revealedKey = null
                                    onArchiveNote(note)
                                },
                                onRestore = {
                                    revealedKey = null
                                    onRestoreNote(note)
                                },
                                onDelete = {
                                    revealedKey = null
                                    onDeleteNote(note)
                                },
                            )
                        }
                    }

                    if (state.notes.isNotEmpty() && state.attachments.isNotEmpty()) {
                        item(key = "note_attachment_spacer") {
                            Spacer(modifier = Modifier.height(14.dp))
                        }
                    }

                    if (state.attachments.isNotEmpty()) {
                        itemsIndexed(
                            items = state.attachments,
                            key = { _, attachment -> "file:${attachment.path.value}" },
                        ) { index, attachment ->
                            AttachmentListRow(
                                attachment = attachment,
                                shape = groupedItemShape(index, state.attachments.size),
                                onClick = { onOpenAttachment(attachment) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
    )
}

@Composable
private fun SectionHeaderWithAction(
    title: String,
    actionIcon: ImageVector,
    actionDescription: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onAction, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = actionIcon,
                contentDescription = actionDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun FolderBreadcrumbs(
    rootName: String,
    currentFolder: String,
    onCreateFolder: (() -> Unit)? = null,
    onSelectFolder: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val segments = remember(currentFolder) {
        val parts = currentFolder.split('/').filter { it.isNotEmpty() }
        buildList(parts.size + 1) {
            add(rootName to "")
            var acc = ""
            for (part in parts) {
                acc = if (acc.isEmpty()) part else "$acc/$part"
                add(part to acc)
            }
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            itemsIndexed(segments, key = { _, (_, path) -> "crumb:$path" }) { index, (label, path) ->
                val isLast = index == segments.lastIndex
                Surface(
                    onClick = { if (!isLast) onSelectFolder(path) },
                    enabled = !isLast,
                    color = if (isLast) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = CircleShape,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isLast) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
                if (!isLast) {
                    Icon(
                        imageVector = GitShardIcons.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        if (onCreateFolder != null) {
            IconButton(onClick = onCreateFolder, modifier = Modifier.size(40.dp)) {
                Icon(
                    imageVector = GitShardIcons.CreateNewFolder,
                    contentDescription = "New folder",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun FolderListRow(
    folder: FolderRow,
    shape: Shape,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = shape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(
                        if (folder.isArchive) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.primaryContainer,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (folder.isArchive) GitShardIcons.Archive else GitShardIcons.Folder,
                    contentDescription = null,
                    tint = if (folder.isArchive) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = folder.name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = folder.noteCount.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = GitShardIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun SwipeableNoteRow(
    note: NoteEntity,
    shape: Shape,
    isFavorite: Boolean,
    isInArchive: Boolean,
    revealed: Boolean,
    onRevealedChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRename: () -> Unit,
    onArchive: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    val revealWidth = if (isInArchive) 124.dp else 178.dp

    SwipeRevealRow(
        expanded = revealed,
        onExpandedChange = onRevealedChange,
        revealWidth = revealWidth,
        shape = shape,
        actions = {
            if (isInArchive) {
                FilledTonalIconButton(
                    onClick = onRestore,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(GitShardIcons.Unarchive, contentDescription = "Restore")
                }
                FilledTonalIconButton(
                    onClick = onDelete,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(GitShardIcons.Delete, contentDescription = "Delete")
                }
            } else {
                FilledTonalIconButton(
                    onClick = onToggleFavorite,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = if (isFavorite) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        contentColor = if (isFavorite) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    ),
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = if (isFavorite) GitShardIcons.Star else GitShardIcons.StarOutline,
                        contentDescription = if (isFavorite) "Remove favorite" else "Favorite",
                    )
                }
                FilledTonalIconButton(onClick = onRename, modifier = Modifier.size(48.dp)) {
                    Icon(GitShardIcons.Edit, contentDescription = "Rename")
                }
                FilledTonalIconButton(
                    onClick = onArchive,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(GitShardIcons.Archive, contentDescription = "Archive")
                }
            }
        },
    ) {
        NoteRowSurface(
            note = note,
            shape = shape,
            showFavoriteStar = isFavorite && !isInArchive,
            showFolderSubtitle = false,
            onClick = {
                if (revealed) {
                    onRevealedChange(false)
                } else {
                    onClick()
                }
            },
            onLongClick = { onRevealedChange(!revealed) },
        )
    }
}

@Composable
internal fun NoteRowSurface(
    note: NoteEntity,
    shape: Shape,
    showFavoriteStar: Boolean,
    showFolderSubtitle: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val formattedDate = remember(note.lastModified) { formatShortDate(note.lastModified) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (showFavoriteStar) {
                        Icon(
                            imageVector = GitShardIcons.Star,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = note.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formattedDate,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showFolderSubtitle && note.folderPath.isNotEmpty()) {
                    Text(
                        text = note.folderPath,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (note.snippet.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = note.snippet,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
    }
}

@Composable
private fun AttachmentListRow(
    attachment: AttachmentRow,
    shape: Shape,
    onClick: () -> Unit,
) {
    val sizeLabel = remember(attachment.fileSize) { formatFileSize(attachment.fileSize) }

    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = shape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = GitShardIcons.Attachment,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = attachment.name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = sizeLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Volatile
private var cachedShortDateFormatter: Pair<Locale, DateTimeFormatter>? = null

internal fun formatShortDate(epochMillis: Long): String {
    if (epochMillis <= 0L) return ""
    val locale = Locale.getDefault()
    val formatter = cachedShortDateFormatter
        ?.takeIf { it.first == locale }
        ?.second
        ?: DateTimeFormatter.ofPattern("d MMM", locale).also {
            cachedShortDateFormatter = locale to it
        }
    return formatter.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1_024L -> "$bytes B"
    bytes < 1_024L * 1_024L -> "${bytes / 1_024L} KB"
    else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1_024.0 * 1_024.0))
}
