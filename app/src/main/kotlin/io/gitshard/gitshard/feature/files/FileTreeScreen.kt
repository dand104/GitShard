package io.gitshard.gitshard.feature.files

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.sync.VaultSyncState
import io.gitshard.gitshard.git.GitErrorKind
import io.gitshard.gitshard.git.SyncResult
import io.gitshard.gitshard.ui.components.GitShardIcons
import io.gitshard.gitshard.ui.components.LocalSharedTransitionScope
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun FileTreeScreen(
    viewModel: FileTreeViewModel,
    onOpenNote: (vaultId: String, notePath: String) -> Unit,
    onAddVault: () -> Unit,
    onRequireSetup: () -> Unit,
    onOpenConflicts: (vaultId: String) -> Unit,
    onOpenSettings: (vaultId: String?) -> Unit,
    onOpenHistory: (vaultId: String) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()

    var showCreateNoteDialog by rememberSaveable { mutableStateOf(false) }
    var showVaultSheet by rememberSaveable { mutableStateOf(false) }
    var showSyncStatusSheet by rememberSaveable { mutableStateOf(false) }
    var showCommitDialog by rememberSaveable { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var selectedNotePathForMenu by rememberSaveable { mutableStateOf<String?>(null) }
    var notePathToRename by rememberSaveable { mutableStateOf<String?>(null) }
    var notePathToDelete by rememberSaveable { mutableStateOf<String?>(null) }

    val selectedNoteForMenu = remember(selectedNotePathForMenu, state.notes) {
        selectedNotePathForMenu?.let { path -> state.notes.firstOrNull { it.path == path } }
    }
    val noteToRename = remember(notePathToRename, state.notes) {
        notePathToRename?.let { path -> state.notes.firstOrNull { it.path == path } }
    }
    val noteToDelete = remember(notePathToDelete, state.notes) {
        notePathToDelete?.let { path -> state.notes.firstOrNull { it.path == path } }
    }

    LaunchedEffect(
        state.isInitialized,
        state.isIndexing,
        state.notes,
        selectedNotePathForMenu,
        notePathToRename,
        notePathToDelete,
    ) {
        if (!state.isInitialized || state.isIndexing) return@LaunchedEffect
        if (selectedNotePathForMenu == null && notePathToRename == null && notePathToDelete == null) {
            return@LaunchedEffect
        }
        val visiblePaths = state.notes.mapTo(HashSet(state.notes.size)) { it.path }
        if (selectedNotePathForMenu != null && selectedNotePathForMenu !in visiblePaths) {
            selectedNotePathForMenu = null
        }
        if (notePathToRename != null && notePathToRename !in visiblePaths) {
            notePathToRename = null
        }
        if (notePathToDelete != null && notePathToDelete !in visiblePaths) {
            notePathToDelete = null
        }
    }

    val toolbarExpanded = rememberToolbarExpanded(listState)

    BackHandler(enabled = state.currentFolder.isNotEmpty()) {
        viewModel.navigateUpFolder()
    }

    LaunchedEffect(state.isInitialized, state.activeVault) {
        if (state.isInitialized && state.activeVault == null) {
            onRequireSetup()
        }
    }

    val scrollContext = "${state.activeVault?.id.orEmpty()}\u0000${state.currentFolder}"
    var lastScrollContext by rememberSaveable { mutableStateOf(scrollContext) }

    LaunchedEffect(scrollContext) {
        if (!state.isInitialized) return@LaunchedEffect
        if (lastScrollContext != scrollContext) {
            lastScrollContext = scrollContext
            listState.scrollToItem(0)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is FileTreeEvent.OpenNote -> onOpenNote(event.vaultId, event.notePath)
                is FileTreeEvent.ShowMessage -> snackbarHostState.showSnackbar(event.message)
            }
        }
    }

    val activeVault = state.activeVault
    val titleText = if (state.currentFolder.isEmpty()) {
        activeVault?.name.orEmpty()
    } else {
        state.currentFolder.substringAfterLast('/')
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .navigationBarsPadding()
                    .padding(bottom = 84.dp),
            )
        },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = titleText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (state.currentFolder.isNotEmpty()) {
                            Text(
                                text = state.currentFolder,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (state.currentFolder.isNotEmpty()) {
                        IconButton(onClick = { viewModel.navigateUpFolder() }) {
                            Icon(GitShardIcons.ArrowBack, contentDescription = "Parent folder")
                        }
                    }
                },
                actions = {
                    SyncStatusAction(
                        syncState = state.syncState,
                        isIndexing = state.isIndexing,
                        onConflictClick = { activeVault?.let { onOpenConflicts(it.id) } },
                        onFailedClick = { showSyncStatusSheet = true },
                    )
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(GitShardIcons.MoreVert, contentDescription = "More actions")
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Sync & Git status") },
                                leadingIcon = { Icon(GitShardIcons.Sync, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    showSyncStatusSheet = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Commit with message") },
                                leadingIcon = { Icon(GitShardIcons.Edit, contentDescription = null) },
                                enabled = state.syncState !is VaultSyncState.Syncing &&
                                    state.syncState !is VaultSyncState.Conflicts,
                                onClick = {
                                    showOverflowMenu = false
                                    showCommitDialog = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Commit history") },
                                leadingIcon = { Icon(GitShardIcons.History, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    activeVault?.let { onOpenHistory(it.id) }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Settings") },
                                leadingIcon = { Icon(GitShardIcons.Settings, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    onOpenSettings(activeVault?.id)
                                },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            SyncIssueBanner(
                syncState = state.syncState,
                onOpenConflicts = { activeVault?.let { onOpenConflicts(it.id) } },
                onInspectError = { showSyncStatusSheet = true },
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                when {
                    !state.isInitialized ||
                        (state.isIndexing && state.totalNoteCount == 0 && state.folders.isEmpty() && state.attachments.isEmpty()) -> {
                        LoadingIndicator(modifier = Modifier.align(Alignment.Center))
                    }

                    state.folders.isEmpty() && state.notes.isEmpty() && state.attachments.isEmpty() -> {
                        EmptyFolderState(
                            isRoot = state.currentFolder.isEmpty(),
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    else -> {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(
                                start = 12.dp,
                                end = 12.dp,
                                top = 4.dp,
                                bottom = navBarBottom + 112.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(
                                items = state.folders,
                                key = { "folder:${it.fullPath}" },
                            ) { folder ->
                                FolderListRow(
                                    folder = folder,
                                    onClick = { viewModel.openFolder(folder.fullPath) },
                                )
                            }

                            if (state.folders.isNotEmpty() && (state.notes.isNotEmpty() || state.attachments.isNotEmpty())) {
                                item(key = "folder_note_spacer") {
                                    Spacer(modifier = Modifier.height(8.dp))
                                }
                            }

                            items(
                                items = state.notes,
                                key = { "note:${it.path}" },
                            ) { note ->
                                NoteListRow(
                                    note = note,
                                    onClick = {
                                        activeVault?.let { onOpenNote(it.id, note.path) }
                                    },
                                    onLongClick = { selectedNotePathForMenu = note.path },
                                )
                            }

                            if (state.notes.isNotEmpty() && state.attachments.isNotEmpty()) {
                                item(key = "note_attachment_spacer") {
                                    Spacer(modifier = Modifier.height(8.dp))
                                }
                            }

                            items(
                                items = state.attachments,
                                key = { "file:${it.path.value}" },
                            ) { attachment ->
                                AttachmentListRow(
                                    attachment = attachment,
                                    onClick = { viewModel.openAttachment(attachment) },
                                )
                            }
                        }
                    }
                }

                HorizontalFloatingToolbar(
                    expanded = toolbarExpanded,
                    floatingActionButton = {
                        FloatingToolbarDefaults.StandardFloatingActionButton(
                            onClick = { showCreateNoteDialog = true },
                        ) {
                            Icon(GitShardIcons.Add, contentDescription = "New note")
                        }
                    },
                    colors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 16.dp),
                ) {
                    IconButton(onClick = viewModel::openDailyNote) {
                        Icon(GitShardIcons.Today, contentDescription = "Daily note")
                    }
                    IconButton(
                        onClick = viewModel::syncNow,
                        enabled = state.syncState !is VaultSyncState.Syncing,
                    ) {
                        Icon(GitShardIcons.Sync, contentDescription = "Sync vault")
                    }
                    IconButton(onClick = { showVaultSheet = true }) {
                        Icon(GitShardIcons.SwapVault, contentDescription = "Switch vault")
                    }
                }
            }
        }
    }

    if (showCreateNoteDialog) {
        NoteNameDialog(
            title = "New note",
            initialValue = "",
            confirmLabel = "Create",
            allowEmpty = true,
            onDismiss = { showCreateNoteDialog = false },
            onConfirm = { name ->
                showCreateNoteDialog = false
                viewModel.createNote(name)
            },
        )
    }

    notePathToRename?.let { path ->
        val target = noteToRename
        NoteNameDialog(
            title = "Rename note",
            initialValue = VaultPath.ofOrNull(path)?.nameWithoutExtension.orEmpty(),
            confirmLabel = "Rename",
            allowEmpty = false,
            confirmEnabled = target != null,
            onDismiss = { notePathToRename = null },
            onConfirm = { newName ->
                target?.let {
                    notePathToRename = null
                    viewModel.renameNote(it, newName)
                }
            },
        )
    }

    noteToDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { notePathToDelete = null },
            title = { Text("Delete note") },
            text = { Text("“${target.title}” will be removed from this vault.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        notePathToDelete = null
                        viewModel.deleteNote(target)
                    },
                ) {
                    Text(
                        text = "Delete",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { notePathToDelete = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    selectedNoteForMenu?.let { target ->
        NoteActionsSheet(
            note = target,
            onDismiss = { selectedNotePathForMenu = null },
            onRename = {
                selectedNotePathForMenu = null
                notePathToRename = target.path
            },
            onDelete = {
                selectedNotePathForMenu = null
                notePathToDelete = target.path
            },
        )
    }

    if (showVaultSheet) {
        VaultSwitcherSheet(
            vaults = state.vaults,
            activeVaultId = activeVault?.id,
            onDismiss = { showVaultSheet = false },
            onSelectVault = { id ->
                showVaultSheet = false
                viewModel.selectVault(id)
            },
            onAddVault = {
                showVaultSheet = false
                onAddVault()
            },
            onOpenSettings = {
                showVaultSheet = false
                onOpenSettings(activeVault?.id)
            },
        )
    }

    if (showSyncStatusSheet && activeVault != null) {
        SyncStatusSheet(
            vault = activeVault,
            syncState = state.syncState,
            lastSyncedAtEpochMillis = state.lastSyncedAtEpochMillis,
            hasPendingChanges = state.hasPendingChanges,
            onDismiss = { showSyncStatusSheet = false },
            onSyncNow = {
                showSyncStatusSheet = false
                viewModel.syncNow()
            },
            onCommitWithMessage = {
                showSyncStatusSheet = false
                showCommitDialog = true
            },
            onClearLockAndRetry = {
                showSyncStatusSheet = false
                viewModel.clearLockAndSync()
            },
            onResolveConflicts = {
                showSyncStatusSheet = false
                onOpenConflicts(activeVault.id)
            },
            onOpenSettings = {
                showSyncStatusSheet = false
                onOpenSettings(activeVault.id)
            },
            onOpenHistory = {
                showSyncStatusSheet = false
                onOpenHistory(activeVault.id)
            },
        )
    }

    if (showCommitDialog) {
        CommitMessageDialog(
            onDismiss = { showCommitDialog = false },
            onConfirm = { message ->
                showCommitDialog = false
                viewModel.syncWithMessage(message)
            },
        )
    }
}

@Composable
private fun rememberToolbarExpanded(listState: LazyListState): Boolean {
    var expanded by remember(listState) { mutableStateOf(true) }
    LaunchedEffect(listState) {
        var previousIndex = listState.firstVisibleItemIndex
        var previousOffset = listState.firstVisibleItemScrollOffset
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                listState.canScrollForward,
            )
        }.collect { (index, offset, canScrollForward) ->
            expanded = when {
                index == 0 && offset == 0 -> true
                !canScrollForward -> true
                index != previousIndex -> index < previousIndex
                offset != previousOffset -> offset < previousOffset
                else -> expanded
            }
            previousIndex = index
            previousOffset = offset
        }
    }
    return expanded
}

@Composable
private fun SyncStatusAction(
    syncState: VaultSyncState,
    isIndexing: Boolean,
    onConflictClick: () -> Unit,
    onFailedClick: () -> Unit,
) {
    when {
        syncState is VaultSyncState.Syncing || isIndexing -> {
            Box(
                modifier = Modifier
                    .padding(end = 4.dp)
                    .size(40.dp),
                contentAlignment = Alignment.Center,
            ) {
                LoadingIndicator(modifier = Modifier.size(24.dp))
            }
        }

        syncState is VaultSyncState.Conflicts -> {
            IconButton(onClick = onConflictClick) {
                Icon(
                    imageVector = GitShardIcons.Warning,
                    contentDescription = "Resolve merge conflicts",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }

        syncState is VaultSyncState.Failed -> {
            IconButton(onClick = onFailedClick) {
                Icon(
                    imageVector = GitShardIcons.Warning,
                    contentDescription = "Sync error details",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }

        else -> Unit
    }
}

@Composable
private fun SyncIssueBanner(
    syncState: VaultSyncState,
    onOpenConflicts: () -> Unit,
    onInspectError: () -> Unit,
) {
    AnimatedVisibility(
        visible = syncState is VaultSyncState.Conflicts || syncState is VaultSyncState.Failed,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        when (syncState) {
            is VaultSyncState.Conflicts -> {
                val preview = syncState.paths.take(2).joinToString(", ") { it.name }
                val extra = if (syncState.paths.size > 2) " +${syncState.paths.size - 2}" else ""
                Surface(
                    onClick = onOpenConflicts,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(GitShardIcons.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Merge conflicts in ${syncState.paths.size} file(s)",
                                style = MaterialTheme.typography.labelLarge,
                            )
                            if (preview.isNotEmpty()) {
                                Text(
                                    text = "$preview$extra",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Text("Resolve", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            is VaultSyncState.Failed -> {
                Surface(
                    onClick = onInspectError,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(GitShardIcons.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = syncState.message,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text("Details", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            else -> Unit
        }
    }
}

@Composable
private fun FolderListRow(
    folder: FolderRow,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = GitShardIcons.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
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
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun NoteListRow(
    note: NoteEntity,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val sharedScope = LocalSharedTransitionScope.current
    val animatedScope = LocalNavAnimatedContentScope.current
    val boundsSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Rect>()
    val formattedDate = remember(note.lastModified) { formatShortDate(note.lastModified) }

    with(sharedScope) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .sharedBounds(
                    sharedContentState = rememberSharedContentState(key = "note:${note.vaultId}:${note.path}"),
                    animatedVisibilityScope = animatedScope,
                    boundsTransform = { _, _ -> boundsSpec },
                )
                .clip(RoundedCornerShape(16.dp))
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 13.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = note.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formattedDate,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (note.snippet.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = note.snippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun AttachmentListRow(
    attachment: AttachmentRow,
    onClick: () -> Unit,
) {
    val sizeLabel = remember(attachment.fileSize) { formatFileSize(attachment.fileSize) }

    Surface(
        onClick = onClick,
        color = Color.Transparent,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = GitShardIcons.Attachment,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = attachment.name,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = sizeLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EmptyFolderState(
    isRoot: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = GitShardIcons.Note,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(32.dp),
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = if (isRoot) "No notes yet" else "Folder is empty",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Tap + to start writing.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NoteNameDialog(
    title: String,
    initialValue: String,
    confirmLabel: String,
    allowEmpty: Boolean,
    confirmEnabled: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by rememberSaveable(initialValue) { mutableStateOf(initialValue) }
    val canConfirm = confirmEnabled && (allowEmpty || text.trim().isNotEmpty())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("Untitled") },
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
            TextButton(
                onClick = { onConfirm(text) },
                enabled = canConfirm,
            ) {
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
private fun NoteActionsSheet(
    note: NoteEntity,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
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
            ListItem(
                leadingContent = { Icon(GitShardIcons.Edit, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClick = onRename),
            ) {
                Text("Rename")
            }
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
            ) {
                Text(
                    text = "Delete",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun VaultSwitcherSheet(
    vaults: List<VaultConfig>,
    activeVaultId: String?,
    onDismiss: () -> Unit,
    onSelectVault: (String) -> Unit,
    onAddVault: () -> Unit,
    onOpenSettings: () -> Unit,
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
            ListItem(
                leadingContent = { Icon(GitShardIcons.Settings, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClick = onOpenSettings),
            ) {
                Text("Settings")
            }
        }
    }
}

@Composable
private fun SyncStatusSheet(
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
    val lastSyncLabel = remember(lastSyncedAtEpochMillis) {
        lastSyncedAtEpochMillis?.let { formatDateTime(it) } ?: "Not synced in this session"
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
            Text(
                text = "Sync & Git status",
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = vault.remoteUrl ?: "Local repository (no remote configured)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Branch: ${vault.defaultBranch} • Last sync: $lastSyncLabel",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when (syncState) {
                is VaultSyncState.Failed -> {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Last sync failed (${formatDateTime(syncState.atEpochMillis)})",
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = syncState.message,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }

                    if (syncState.errorKind == GitErrorKind.LOCK) {
                        Button(
                            onClick = onClearLockAndRetry,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Clear stale Git lock & retry")
                        }
                    } else {
                        Button(
                            onClick = onSyncNow,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Retry sync")
                        }
                    }

                    if (vault.remoteUrl != null || syncState.errorKind == GitErrorKind.AUTH) {
                        OutlinedButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Update token in Settings")
                        }
                    }
                }

                is VaultSyncState.Conflicts -> {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "${syncState.paths.size} file(s) have unresolved merge conflicts.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                    Button(
                        onClick = onResolveConflicts,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Resolve conflicts")
                    }
                }

                else -> {
                    val summary = when (syncState) {
                        VaultSyncState.Idle -> if (hasPendingChanges) "Unsynced session changes" else "Ready"
                        is VaultSyncState.Syncing -> "Syncing (${syncState.phase.name.lowercase()})…"
                        is VaultSyncState.Synced if hasPendingChanges -> "Unsynced session changes"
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
                    Text(
                        text = "Status: $summary",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onSyncNow,
                            enabled = syncState !is VaultSyncState.Syncing,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Sync now")
                        }
                        OutlinedButton(
                            onClick = onCommitWithMessage,
                            enabled = syncState !is VaultSyncState.Syncing,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Commit…")
                        }
                    }
                }
            }

            HorizontalDivider()
            ListItem(
                leadingContent = { Icon(GitShardIcons.History, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClick = onOpenHistory),
            ) {
                Text("Commit history")
            }
            ListItem(
                leadingContent = { Icon(GitShardIcons.Settings, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClick = onOpenSettings),
            ) {
                Text("Vault & app settings")
            }
        }
    }
}

@Composable
private fun CommitMessageDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var message by rememberSaveable { mutableStateOf("") }
    val canConfirm = message.trim().isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Commit & sync") },
        text = {
            OutlinedTextField(
                value = message,
                onValueChange = { message = it },
                label = { Text("Commit message") },
                placeholder = { Text("Update notes") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { if (canConfirm) onConfirm(message) },
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(message) },
                enabled = canConfirm,
            ) {
                Text("Commit & sync")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Volatile
private var cachedShortDateFormatter: Pair<Locale, DateTimeFormatter>? = null
@Volatile
private var cachedDateTimeFormatter: Pair<Locale, DateTimeFormatter>? = null

private fun formatShortDate(epochMillis: Long): String {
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

private fun formatDateTime(epochMillis: Long): String {
    if (epochMillis <= 0L) return ""
    val locale = Locale.getDefault()
    val formatter = cachedDateTimeFormatter
        ?.takeIf { it.first == locale }
        ?.second
        ?: DateTimeFormatter.ofPattern("d MMM, HH:mm", locale).also {
            cachedDateTimeFormatter = locale to it
        }
    return formatter.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1_024L -> "$bytes B"
    bytes < 1_024L * 1_024L -> "${bytes / 1_024L} KB"
    else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1_024.0 * 1_024.0))
}
