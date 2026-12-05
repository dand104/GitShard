package io.gitshard.gitshard.feature.conflicts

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.gitshard.gitshard.git.ConflictChoice
import io.gitshard.gitshard.git.ConflictKind
import io.gitshard.gitshard.git.ConflictSegment
import io.gitshard.gitshard.ui.components.GitShardIcons

@Composable
fun ConflictsScreen(
    viewModel: ConflictsViewModel,
    onBack: () -> Unit,
    onOpenEditor: (vaultId: String, notePath: String) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showAbortConfirm by rememberSaveable { mutableStateOf(false) }
    var skipInitialResume by remember { mutableStateOf(true) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (skipInitialResume) {
            skipInitialResume = false
        } else {
            viewModel.refresh()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is ConflictsEvent.ShowMessage -> snackbarHostState.showSnackbar(event.message)
                is ConflictsEvent.ResolvedAll -> {
                    event.message?.let { snackbarHostState.showSnackbar(it) }
                    onBack()
                }
                ConflictsEvent.MergeAborted -> onBack()
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.navigationBarsPadding(),
            )
        },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(GitShardIcons.ArrowBack, contentDescription = "Back")
                    }
                },
                title = {
                    Column {
                        Text("Merge conflicts", style = MaterialTheme.typography.titleLarge)
                        if (!state.isLoading) {
                            Text(
                                text = "${state.items.size} file(s) remaining",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    TextButton(
                        onClick = { showAbortConfirm = true },
                        enabled = !state.isLoading && !state.isAborting && state.items.none { it.isResolving },
                    ) {
                        Text(
                            text = "Abort merge",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when {
                state.isLoading || state.isAborting -> {
                    LoadingIndicator(modifier = Modifier.align(Alignment.Center))
                }

                state.loadError != null -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = state.loadError.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(onClick = viewModel::refresh) {
                            Text("Retry")
                        }
                    }
                }

                state.items.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = GitShardIcons.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(32.dp),
                        )
                        Text("No unresolved conflicts", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = onBack) {
                            Text("Back to files")
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 8.dp,
                            bottom = navBarBottom + 24.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(
                            items = state.items,
                            key = { it.file.path.value },
                        ) { item ->
                            ConflictFileCard(
                                item = item,
                                anyBusy = state.isAborting || item.isResolving,
                                onSelectHunk = { hunkId, choice ->
                                    viewModel.selectHunkChoice(item.file.path, hunkId, choice)
                                },
                                onSelectAll = { choice ->
                                    viewModel.selectAllForFile(item.file.path, choice)
                                },
                                onApplyContent = { viewModel.applyContentResolution(item.file.path) },
                                onKeepLocal = { viewModel.resolveBinaryOrMissing(item.file.path, deleted = false) },
                                onDeleteFile = { viewModel.resolveBinaryOrMissing(item.file.path, deleted = true) },
                                onOpenEditor = { onOpenEditor(state.vaultId, item.file.path.value) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAbortConfirm) {
        AlertDialog(
            onDismissRequest = { showAbortConfirm = false },
            title = { Text("Abort merge?") },
            text = {
                Text("All merge changes and conflict resolutions will be discarded, restoring files to before the sync.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAbortConfirm = false
                        viewModel.abortMerge()
                    },
                ) {
                    Text("Abort merge", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAbortConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun ConflictFileCard(
    item: ConflictItemUi,
    anyBusy: Boolean,
    onSelectHunk: (Int, ConflictChoice) -> Unit,
    onSelectAll: (ConflictChoice) -> Unit,
    onApplyContent: () -> Unit,
    onKeepLocal: () -> Unit,
    onDeleteFile: () -> Unit,
    onOpenEditor: () -> Unit,
) {
    val file = item.file

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = file.path.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (file.path.folderPath.isNotEmpty()) {
                        Text(
                            text = file.path.folderPath,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (file.path.isMarkdown && file.kind != ConflictKind.DELETED_OR_MISSING &&
                    (file.kind == ConflictKind.CONTENT || file.isCleanText)
                ) {
                    TextButton(
                        onClick = onOpenEditor,
                        enabled = !anyBusy,
                    ) {
                        Text("Edit")
                    }
                }
            }

            when (file.kind) {
                ConflictKind.CONTENT -> {
                    val doc = file.document
                    if (doc != null) {
                        if (doc.hunks.size > 1) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { onSelectAll(ConflictChoice.Ours) },
                                    enabled = !anyBusy,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("All local")
                                }
                                OutlinedButton(
                                    onClick = { onSelectAll(ConflictChoice.Theirs) },
                                    enabled = !anyBusy,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("All remote")
                                }
                            }
                        }

                        doc.segments.forEach { segment ->
                            when (segment) {
                                is ConflictSegment.Context -> {
                                    val preview = remember(segment) { previewContext(segment.lines) }
                                    if (preview.isNotEmpty()) {
                                        Text(
                                            text = preview,
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 4.dp),
                                        )
                                    }
                                }

                                is ConflictSegment.Hunk -> {
                                    ConflictHunkBlock(
                                        hunk = segment,
                                        selectedChoice = item.hunkChoices[segment.id],
                                        enabled = !anyBusy,
                                        onSelectChoice = { choice -> onSelectHunk(segment.id, choice) },
                                    )
                                }
                            }
                        }

                        Button(
                            onClick = onApplyContent,
                            enabled = item.canApplyContent && !anyBusy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (item.isResolving) {
                                LoadingIndicator(
                                    modifier = Modifier.size(20.dp),
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Text("Save & mark resolved")
                            }
                        }
                    }
                }

                ConflictKind.BINARY_OR_UNPARSEABLE,
                ConflictKind.DELETED_OR_MISSING,
                    -> {
                    val description = when {
                        file.kind == ConflictKind.DELETED_OR_MISSING ->
                            "File is missing on disk (deleted or moved during sync)."
                        file.isCleanText ->
                            "No conflict markers on disk (delete/modify conflict or markers already removed)."
                        else ->
                            "Binary or large file conflict cannot be merged line by line."
                    }
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onKeepLocal,
                            enabled = !anyBusy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Keep local")
                        }
                        OutlinedButton(
                            onClick = onDeleteFile,
                            enabled = !anyBusy,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = "Delete file",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConflictHunkBlock(
    hunk: ConflictSegment.Hunk,
    selectedChoice: ConflictChoice?,
    enabled: Boolean,
    onSelectChoice: (ConflictChoice) -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        HorizontalDivider()
        Text(
            text = "Conflict #${hunk.id + 1}",
            style = MaterialTheme.typography.labelLarge,
        )

        hunk.baseText("\n")?.let { base ->
            HunkSideBox(
                label = "Base" + (hunk.baseLabel?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""),
                body = base.ifEmpty { "(empty)" },
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        HunkSideBox(
            label = "Local (${hunk.oursLabel.ifEmpty { "HEAD" }})",
            body = hunk.oursText("\n").ifEmpty { "(empty)" },
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            labelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )

        HunkSideBox(
            label = "Remote (${hunk.theirsLabel.ifEmpty { "remote" }})",
            body = hunk.theirsText("\n").ifEmpty { "(empty)" },
            containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
            labelColor = MaterialTheme.colorScheme.onTertiaryContainer,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        ) {
            ToggleButton(
                checked = selectedChoice == ConflictChoice.Ours,
                onCheckedChange = { if (it) onSelectChoice(ConflictChoice.Ours) },
                enabled = enabled,
                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                modifier = Modifier.weight(1f),
            ) {
                Text("Local")
            }
            ToggleButton(
                checked = selectedChoice == ConflictChoice.Theirs,
                onCheckedChange = { if (it) onSelectChoice(ConflictChoice.Theirs) },
                enabled = enabled,
                shapes = ButtonGroupDefaults.connectedMiddleButtonShapes(),
                modifier = Modifier.weight(1f),
            ) {
                Text("Remote")
            }
            ToggleButton(
                checked = selectedChoice == ConflictChoice.BothOursFirst,
                onCheckedChange = { if (it) onSelectChoice(ConflictChoice.BothOursFirst) },
                enabled = enabled,
                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                modifier = Modifier.weight(1f),
            ) {
                Text("Both")
            }
        }
    }
}

@Composable
private fun HunkSideBox(
    label: String,
    body: String,
    containerColor: Color,
    labelColor: Color,
) {
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = labelColor,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

private fun previewContext(lines: List<String>): String {
    if (lines.isEmpty()) return ""
    val cleaned = lines.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
    if (cleaned.isEmpty()) return ""
    return if (cleaned.size <= 4) {
        cleaned.joinToString("\n")
    } else {
        (cleaned.take(2) + "…" + cleaned.takeLast(2)).joinToString("\n")
    }
}
