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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.ui.components.DateFormatters
import io.gitshard.gitshard.ui.components.GitShardIcons
import io.gitshard.gitshard.ui.components.groupedItemShape
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

@Composable
internal fun FilesTab(
    stateFlow: StateFlow<FilesTabUiState>,
    onRefresh: () -> Unit,
    onCreateFolder: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onOpenNote: (NoteEntity) -> Unit,
    onToggleFavorite: (NoteEntity) -> Unit,
    onRenameNote: (NoteEntity, String) -> Unit,
    onArchiveNote: (NoteEntity) -> Unit,
    onRestoreNote: (NoteEntity) -> Unit,
    onDeleteNote: (NoteEntity) -> Unit,
    onOpenAttachment: (AttachmentRow) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    var notePathForActions by rememberSaveable { mutableStateOf<String?>(null) }
    var notePathToRename by rememberSaveable { mutableStateOf<String?>(null) }
    var notePathToDelete by rememberSaveable { mutableStateOf<String?>(null) }

    val scrollContext = "${state.activeVaultId.orEmpty()}\u0000${state.currentFolder}"
    var lastScrollContext by rememberSaveable { mutableStateOf(scrollContext) }

    LaunchedEffect(scrollContext) {
        if (!state.isInitialized) return@LaunchedEffect
        if (lastScrollContext != scrollContext) {
            lastScrollContext = scrollContext
            listState.scrollToItem(0)
        }
    }

    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val isInitialLoading = !state.isInitialized ||
        (state.isIndexing && state.totalNoteCount == 0 && state.folders.isEmpty() && state.attachments.isEmpty())
    val isEmpty = state.folders.isEmpty() &&
        state.notes.isEmpty() &&
        state.attachments.isEmpty() &&
        state.favoriteNotes.isEmpty()

    WorkspacePullToRefreshBox(
        isRefreshing = state.isPullRefreshing,
        onRefresh = onRefresh,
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
                            rootName = state.vaultName.ifEmpty { "Vault" },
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
                                rootName = state.vaultName.ifEmpty { "Vault" },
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
                            NoteRowSurface(
                                note = note,
                                shape = groupedItemShape(index, state.favoriteNotes.size),
                                showFavoriteStar = true,
                                showFolderSubtitle = false,
                                onClick = { onOpenNote(note) },
                                onLongClick = { notePathForActions = note.path },
                                onMoreClick = { notePathForActions = note.path },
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
                            NoteRowSurface(
                                note = note,
                                shape = groupedItemShape(index, state.notes.size),
                                showFavoriteStar = !state.isInArchive && note.path in state.favoritePaths,
                                showFolderSubtitle = false,
                                onClick = { onOpenNote(note) },
                                onLongClick = { notePathForActions = note.path },
                                onMoreClick = { notePathForActions = note.path },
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

    fun findNote(path: String?): NoteEntity? = path?.let { p ->
        state.notes.firstOrNull { it.path == p }
            ?: state.favoriteNotes.firstOrNull { it.path == p }
    }

    findNote(notePathForActions)?.let { note ->
        NoteActionsSheet(
            note = note,
            isFavorite = note.path in state.favoritePaths,
            isInArchive = state.isInArchive,
            onDismiss = { notePathForActions = null },
            onToggleFavorite = {
                notePathForActions = null
                onToggleFavorite(note)
            },
            onRename = {
                notePathForActions = null
                notePathToRename = note.path
            },
            onArchive = {
                notePathForActions = null
                onArchiveNote(note)
            },
            onRestore = {
                notePathForActions = null
                onRestoreNote(note)
            },
            onDelete = {
                notePathForActions = null
                notePathToDelete = note.path
            },
        )
    }

    notePathToRename?.let { path ->
        val target = findNote(path)
        NameInputDialog(
            title = "Rename note",
            initialValue = VaultPath.ofOrNull(path)?.nameWithoutExtension.orEmpty(),
            placeholder = "Note name",
            confirmLabel = "Rename",
            confirmEnabled = target != null,
            onDismiss = { notePathToRename = null },
            onConfirm = { newName ->
                target?.let {
                    notePathToRename = null
                    onRenameNote(it, newName)
                }
            },
        )
    }

    findNote(notePathToDelete)?.let { target ->
        DeleteNoteDialog(
            noteTitle = target.title,
            onDismiss = { notePathToDelete = null },
            onConfirm = {
                notePathToDelete = null
                onDeleteNote(target)
            },
        )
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
    val segments = remember(rootName, currentFolder) {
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
internal fun NoteRowSurface(
    note: NoteEntity,
    shape: Shape,
    showFavoriteStar: Boolean,
    showFolderSubtitle: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onMoreClick: (() -> Unit)? = null,
) {
    val formattedDate = remember(note.lastModified) { DateFormatters.formatShortDate(note.lastModified) }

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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 18.dp,
                    end = if (onMoreClick != null) 6.dp else 18.dp,
                    top = 14.dp,
                    bottom = 14.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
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
            if (onMoreClick != null) {
                IconButton(onClick = onMoreClick, modifier = Modifier.size(40.dp)) {
                    Icon(
                        imageVector = GitShardIcons.MoreVert,
                        contentDescription = "Note actions",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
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

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1_024L -> "$bytes B"
    bytes < 1_024L * 1_024L -> "${bytes / 1_024L} KB"
    else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1_024.0 * 1_024.0))
}
