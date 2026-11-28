package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import io.gitshard.gitshard.ui.components.GitShardIcons
import io.gitshard.gitshard.ui.components.LocalSharedTransitionScope

@Composable
fun EditorScreen(
    viewModel: EditorViewModel,
    onBack: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val sharedScope = LocalSharedTransitionScope.current
    val animatedScope = LocalNavAnimatedContentScope.current
    val boundsSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Rect>()

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.flushSave()
    }

    DisposableEffect(viewModel) {
        onDispose { viewModel.flushSave() }
    }

    with(sharedScope) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxSize()
                .sharedBounds(
                    sharedContentState = rememberSharedContentState(
                        key = "note:${state.vaultId}:${state.notePath.value}",
                    ),
                    animatedVisibilityScope = animatedScope,
                    boundsTransform = { _, _ -> boundsSpec },
                ),
        ) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.surface,
                contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
                topBar = {
                    TopAppBar(
                        navigationIcon = {
                            IconButton(
                                onClick = {
                                    viewModel.flushSave()
                                    onBack()
                                },
                            ) {
                                Icon(GitShardIcons.ArrowBack, contentDescription = "Back")
                            }
                        },
                        title = {
                            Column {
                                Text(
                                    text = state.displayTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (state.folderSubtitle.isNotEmpty()) {
                                    Text(
                                        text = state.folderSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        actions = {
                            SaveStateLabel(
                                saveState = state.saveState,
                                onRetry = viewModel::retrySave,
                                modifier = Modifier.padding(end = 12.dp),
                            )
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                        ),
                    )
                },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
                ) {
                    when {
                        state.isLoading -> {
                            LoadingIndicator(modifier = Modifier.align(Alignment.Center))
                        }

                        state.loadError != null -> {
                            Text(
                                text = state.loadError.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(24.dp),
                            )
                        }

                        else -> {
                            val fontSize = state.fontSizeSp.sp
                            val textStyle = TextStyle(
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = fontSize,
                                lineHeight = (state.fontSizeSp * 1.55f).sp,
                                fontFamily = if (state.monospace) FontFamily.Monospace else FontFamily.Default,
                            )

                            BasicTextField(
                                state = viewModel.textFieldState,
                                textStyle = textStyle,
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                lineLimits = TextFieldLineLimits.MultiLine(),
                                scrollState = rememberScrollState(),
                                decorator = { innerTextField ->
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(
                                                start = 20.dp,
                                                end = 20.dp,
                                                top = 8.dp,
                                                bottom = 88.dp,
                                            ),
                                    ) {
                                        if (viewModel.textFieldState.text.isEmpty()) {
                                            Text(
                                                text = "Start writing…",
                                                style = textStyle.copy(
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                                ),
                                            )
                                        }
                                        innerTextField()
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                            )

                            val undoState = viewModel.textFieldState.undoState
                            HorizontalFloatingToolbar(
                                expanded = true,
                                colors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            ) {
                                Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                                    IconButton(
                                        onClick = { undoState.undo() },
                                        enabled = undoState.canUndo,
                                    ) {
                                        Icon(GitShardIcons.Undo, contentDescription = "Undo")
                                    }
                                    IconButton(
                                        onClick = { undoState.redo() },
                                        enabled = undoState.canRedo,
                                    ) {
                                        Icon(GitShardIcons.Redo, contentDescription = "Redo")
                                    }
                                    IconButton(
                                        onClick = {
                                            MarkdownEditActions.toggleLinePrefix(viewModel.textFieldState, "## ")
                                        },
                                    ) {
                                        Icon(GitShardIcons.Heading, contentDescription = "Heading")
                                    }
                                    IconButton(
                                        onClick = {
                                            MarkdownEditActions.toggleLinePrefix(viewModel.textFieldState, "- [ ] ")
                                        },
                                    ) {
                                        Icon(GitShardIcons.CheckBox, contentDescription = "Task")
                                    }
                                    IconButton(
                                        onClick = {
                                            MarkdownEditActions.wrapSelection(viewModel.textFieldState, "**")
                                        },
                                    ) {
                                        Icon(GitShardIcons.FormatBold, contentDescription = "Bold")
                                    }
                                    IconButton(
                                        onClick = {
                                            MarkdownEditActions.wrapSelection(viewModel.textFieldState, "[[", "]]")
                                        },
                                    ) {
                                        Icon(GitShardIcons.Link, contentDescription = "Wikilink")
                                    }
                                    IconButton(
                                        onClick = {
                                            MarkdownEditActions.wrapSelection(viewModel.textFieldState, "`")
                                        },
                                    ) {
                                        Icon(GitShardIcons.Code, contentDescription = "Inline code")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SaveStateLabel(
    saveState: EditorSaveState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (label, color) = when (saveState) {
        EditorSaveState.SAVING -> "Saving…" to MaterialTheme.colorScheme.onSurfaceVariant
        EditorSaveState.ERROR -> "Retry save" to MaterialTheme.colorScheme.error
        EditorSaveState.DIRTY -> "Editing" to MaterialTheme.colorScheme.onSurfaceVariant
        EditorSaveState.IDLE,
        EditorSaveState.SAVED,
            -> return
    }
    val labelModifier = if (saveState == EditorSaveState.ERROR) {
        modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onRetry)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    } else {
        modifier.padding(horizontal = 4.dp)
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = labelModifier,
    )
}
