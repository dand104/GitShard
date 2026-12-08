package io.gitshard.gitshard.feature.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.sync.VaultSyncState
import io.gitshard.gitshard.ui.components.GitShardIcons
import io.gitshard.gitshard.ui.components.StatusBanner
import io.gitshard.gitshard.ui.theme.SyncOkDark
import io.gitshard.gitshard.ui.theme.SyncOkLight
import io.gitshard.gitshard.ui.theme.SyncPendingDark
import io.gitshard.gitshard.ui.theme.SyncPendingLight
import kotlinx.coroutines.launch

@Composable
fun WorkspaceScreen(
    viewModel: WorkspaceViewModel,
    onOpenNote: (vaultId: String, notePath: String, isNew: Boolean) -> Unit,
    onAddVault: () -> Unit,
    onRequireSetup: () -> Unit,
    onOpenConflicts: (vaultId: String) -> Unit,
    onOpenSettings: (vaultId: String?) -> Unit,
    onOpenHistory: (vaultId: String) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val searchState by viewModel.searchUiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val pagerState = rememberPagerState(pageCount = { WorkspaceTab.entries.size })
    val scope = rememberCoroutineScope()

    var showSearch by rememberSaveable { mutableStateOf(false) }
    var showCreateFolderDialog by rememberSaveable { mutableStateOf(false) }
    var showVaultSheet by rememberSaveable { mutableStateOf(false) }
    var showSyncStatusSheet by rememberSaveable { mutableStateOf(false) }
    var showCommitDialog by rememberSaveable { mutableStateOf(false) }
    var notePathToRename by rememberSaveable { mutableStateOf<String?>(null) }
    var notePathToDelete by rememberSaveable { mutableStateOf<String?>(null) }

    val noteToRename = remember(notePathToRename, state.notes, state.favoriteNotes) {
        notePathToRename?.let { path ->
            state.notes.firstOrNull { it.path == path }
                ?: state.favoriteNotes.firstOrNull { it.path == path }
        }
    }
    val noteToDelete = remember(notePathToDelete, state.notes) {
        notePathToDelete?.let { path -> state.notes.firstOrNull { it.path == path } }
    }

    val currentTab = WorkspaceTab.entries[pagerState.currentPage]

    BackHandler(enabled = showSearch) {
        showSearch = false
        viewModel.clearSearch()
    }
    BackHandler(enabled = !showSearch && currentTab == WorkspaceTab.FILES && state.currentFolder.isNotEmpty()) {
        viewModel.navigateUpFolder()
    }
    BackHandler(enabled = !showSearch && currentTab == WorkspaceTab.TAGS && state.selectedTag != null) {
        viewModel.selectTag(null)
    }

    LaunchedEffect(state.isInitialized, state.activeVault) {
        if (state.isInitialized && state.activeVault == null) {
            onRequireSetup()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is WorkspaceEvent.OpenNote -> onOpenNote(event.vaultId, event.notePath, event.isNew)
                is WorkspaceEvent.ShowMessage -> snackbarHostState.showSnackbar(event.message)
                is WorkspaceEvent.NoteArchived -> {
                    val result = snackbarHostState.showSnackbar(
                        message = "Moved to Archive",
                        actionLabel = "Undo",
                        duration = SnackbarDuration.Short,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        viewModel.restoreNote(event.vaultId, event.archivedPath)
                    }
                }
            }
        }
    }

    val activeVault = state.activeVault
    val showFolderHeader = currentTab == WorkspaceTab.FILES && state.currentFolder.isNotEmpty()
    val showTopProgress = (state.syncState is VaultSyncState.Syncing && !state.isPullRefreshing) || state.isIndexing

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
            snackbarHost = {
                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(bottom = 92.dp),
                )
            },
            topBar = {
                Column {
                    TopAppBar(
                        navigationIcon = {
                            if (showFolderHeader) {
                                IconButton(onClick = { viewModel.navigateUpFolder() }) {
                                    Icon(GitShardIcons.ArrowBack, contentDescription = "Parent folder")
                                }
                            }
                        },
                        title = {
                            if (showFolderHeader) {
                                Text(
                                    text = state.currentFolder.substringAfterLast('/'),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.titleLarge,
                                )
                            } else {
                                VaultPillButton(
                                    vaultName = activeVault?.name.orEmpty(),
                                    syncState = state.syncState,
                                    hasPendingChanges = state.hasPendingChanges,
                                    onClick = { showVaultSheet = true },
                                )
                            }
                        },
                        actions = {
                            IconButton(onClick = viewModel::openDailyNote) {
                                Icon(GitShardIcons.Today, contentDescription = "Daily note")
                            }
                            IconButton(onClick = { showSearch = true }) {
                                Icon(GitShardIcons.Search, contentDescription = "Search")
                            }
                            SyncActionButton(
                                syncState = state.syncState,
                                hasPendingChanges = state.hasPendingChanges,
                                onClick = {
                                    if (state.syncState is VaultSyncState.Conflicts) {
                                        activeVault?.let { onOpenConflicts(it.id) }
                                    } else {
                                        showSyncStatusSheet = true
                                    }
                                },
                            )
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                        ),
                    )
                    if (showTopProgress) {
                        LinearWavyProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
        ) { innerPadding ->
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
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                    ) { page ->
                        when (WorkspaceTab.entries[page]) {
                            WorkspaceTab.FILES -> FilesTab(
                                state = state,
                                onRefresh = viewModel::pullToSync,
                                onCreateFolder = { showCreateFolderDialog = true },
                                onOpenFolder = viewModel::openFolder,
                                onOpenNote = { note -> activeVault?.let { onOpenNote(it.id, note.path, false) } },
                                onToggleFavorite = viewModel::toggleFavorite,
                                onRenameNote = { note -> notePathToRename = note.path },
                                onArchiveNote = viewModel::archiveNote,
                                onRestoreNote = { note ->
                                    viewModel.restoreNote(note.vaultId, VaultPath.of(note.path))
                                },
                                onDeleteNote = { note -> notePathToDelete = note.path },
                                onOpenAttachment = viewModel::openAttachment,
                            )

                            WorkspaceTab.TASKS -> TasksTab(
                                tasks = state.tasks,
                                openCount = state.openTaskCount,
                                showCompleted = state.showCompletedTasks,
                                isRefreshing = state.isPullRefreshing,
                                onRefresh = viewModel::pullToSync,
                                onToggleShowCompleted = viewModel::setShowCompletedTasks,
                                onToggleTask = viewModel::toggleTask,
                                onOpenNote = { task -> onOpenNote(task.vaultId, task.notePath, false) },
                            )

                            WorkspaceTab.TAGS -> TagsTab(
                                tags = state.tags,
                                selectedTag = state.selectedTag,
                                notes = state.notesForSelectedTag,
                                isRefreshing = state.isPullRefreshing,
                                onRefresh = viewModel::pullToSync,
                                onSelectTag = viewModel::selectTag,
                                onOpenNote = { note -> activeVault?.let { onOpenNote(it.id, note.path, false) } },
                            )
                        }
                    }

                    HorizontalFloatingToolbar(
                        expanded = true,
                        colors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
                        floatingActionButton = {
                            FloatingActionButton(
                                onClick = viewModel::createQuickNote,
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.size(60.dp),
                            ) {
                                Icon(
                                    imageVector = GitShardIcons.Add,
                                    contentDescription = "New note",
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(bottom = 18.dp),
                    ) {
                        ToolbarTabButton(
                            selected = currentTab == WorkspaceTab.FILES,
                            icon = GitShardIcons.Folder,
                            contentDescription = "Files",
                            onClick = { scope.launch { pagerState.animateScrollToPage(WorkspaceTab.FILES.ordinal) } },
                        )
                        ToolbarTabButton(
                            selected = currentTab == WorkspaceTab.TASKS,
                            icon = GitShardIcons.CheckBox,
                            contentDescription = "Tasks",
                            badgeCount = state.openTaskCount,
                            onClick = { scope.launch { pagerState.animateScrollToPage(WorkspaceTab.TASKS.ordinal) } },
                        )
                        ToolbarTabButton(
                            selected = currentTab == WorkspaceTab.TAGS,
                            icon = GitShardIcons.Tag,
                            contentDescription = "Tags",
                            onClick = { scope.launch { pagerState.animateScrollToPage(WorkspaceTab.TAGS.ordinal) } },
                        )
                    }
                }
            }
        }

        if (showSearch) {
            SearchOverlay(
                searchState = searchState,
                tags = state.tags,
                onQueryChange = viewModel::updateSearchQuery,
                onToggleTag = viewModel::toggleSearchTag,
                onOpenNote = { note ->
                    showSearch = false
                    viewModel.clearSearch()
                    activeVault?.let { onOpenNote(it.id, note.path, false) }
                },
                onDismiss = {
                    showSearch = false
                    viewModel.clearSearch()
                },
            )
        }
    }

    if (showCreateFolderDialog) {
        NameInputDialog(
            title = "New folder",
            initialValue = "",
            placeholder = "Folder name",
            confirmLabel = "Create",
            onDismiss = { showCreateFolderDialog = false },
            onConfirm = { name ->
                showCreateFolderDialog = false
                viewModel.createFolder(name)
            },
        )
    }

    notePathToRename?.let { path ->
        val target = noteToRename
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
                    viewModel.renameNote(it, newName)
                }
            },
        )
    }

    noteToDelete?.let { target ->
        DeleteNoteDialog(
            noteTitle = target.title,
            onDismiss = { notePathToDelete = null },
            onConfirm = {
                notePathToDelete = null
                viewModel.deleteNote(target)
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
private fun VaultPillButton(
    vaultName: String,
    syncState: VaultSyncState,
    hasPendingChanges: Boolean,
    onClick: () -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val dotColor: Color = when {
        syncState is VaultSyncState.Conflicts || syncState is VaultSyncState.Failed ->
            MaterialTheme.colorScheme.error
        hasPendingChanges -> if (dark) SyncPendingDark else SyncPendingLight
        syncState is VaultSyncState.Synced -> if (dark) SyncOkDark else SyncOkLight
        else -> MaterialTheme.colorScheme.outline
    }

    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = CircleShape,
        modifier = Modifier.heightIn(min = 42.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = vaultName.ifEmpty { "Vault" },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = GitShardIcons.ArrowDropDown,
                contentDescription = "Switch vault",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun SyncActionButton(
    syncState: VaultSyncState,
    hasPendingChanges: Boolean,
    onClick: () -> Unit,
) {
    val isIssue = syncState is VaultSyncState.Conflicts || syncState is VaultSyncState.Failed
    IconButton(onClick = onClick) {
        BadgedBox(
            badge = {
                if (hasPendingChanges && !isIssue) {
                    Badge(containerColor = MaterialTheme.colorScheme.tertiary)
                }
            },
        ) {
            Icon(
                imageVector = if (isIssue) GitShardIcons.Warning else GitShardIcons.Sync,
                contentDescription = "Git status",
                tint = if (isIssue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ToolbarTabButton(
    selected: Boolean,
    icon: ImageVector,
    contentDescription: String,
    badgeCount: Int = 0,
    onClick: () -> Unit,
) {
    val iconContent: @Composable () -> Unit = {
        BadgedBox(
            badge = {
                if (badgeCount > 0) {
                    Badge {
                        Text(if (badgeCount > 99) "99+" else badgeCount.toString())
                    }
                }
            },
        ) {
            Icon(icon, contentDescription = contentDescription)
        }
    }

    if (selected) {
        FilledTonalIconButton(onClick = onClick, modifier = Modifier.size(48.dp), content = iconContent)
    } else {
        IconButton(onClick = onClick, modifier = Modifier.size(48.dp), content = iconContent)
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
                StatusBanner(
                    message = "Merge conflicts (${syncState.paths.size})",
                    subtitle = "$preview$extra".takeIf { preview.isNotEmpty() },
                    actionLabel = "Resolve",
                    onClick = onOpenConflicts,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            is VaultSyncState.Failed -> {
                StatusBanner(
                    message = syncState.message,
                    actionLabel = "Details",
                    onClick = onInspectError,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            else -> Unit
        }
    }
}
