package io.gitshard.gitshard.feature.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.markdown.BaseParser
import io.gitshard.gitshard.markdown.ParsedNote
import io.gitshard.gitshard.ui.components.GitShardIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PAGE_EDIT = 0
private const val PAGE_PREVIEW = 1

@Composable
fun EditorScreen(
    viewModel: EditorViewModel,
    isActive: Boolean = true,
    onNoteStateChanged: (path: String, isNew: Boolean) -> Unit = { _, _ -> },
    onOpenNote: (vaultId: String, notePath: String) -> Unit = { _, _ -> },
    onBack: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val pagerState = rememberPagerState(initialPage = PAGE_EDIT, pageCount = { 2 })
    val editorScrollState = rememberScrollState()
    val previewListState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    var showCompareDialog by rememberSaveable { mutableStateOf(false) }
    var showInfoSheet by rememberSaveable { mutableStateOf(false) }
    var toolbarExpanded by rememberSaveable { mutableStateOf(true) }
    var titleWasFocused by remember { mutableStateOf(false) }
    var initialFocusApplied by rememberSaveable { mutableStateOf(false) }

    val titleFocusRequester = remember { FocusRequester() }
    val bodyFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current

    val isPreviewPage by remember(pagerState) {
        derivedStateOf { pagerState.currentPage == PAGE_PREVIEW }
    }
    val shouldRenderPreview by remember(pagerState) {
        derivedStateOf {
            pagerState.currentPage == PAGE_PREVIEW ||
                pagerState.targetPage == PAGE_PREVIEW ||
                pagerState.currentPageOffsetFraction > 0f
        }
    }
    val topBarTitleThresholdPx = remember(density) { with(density) { 40.dp.toPx() } }
    val toolbarScrollThresholdPx = remember(density) { with(density) { 24.dp.toPx() } }
    val showTopBarTitle by remember(topBarTitleThresholdPx, pagerState, editorScrollState, previewListState) {
        derivedStateOf {
            if (isPreviewPage) {
                previewListState.firstVisibleItemIndex > 0 ||
                    previewListState.firstVisibleItemScrollOffset > topBarTitleThresholdPx
            } else {
                editorScrollState.value > topBarTitleThresholdPx
            }
        }
    }

    val previewBlocks by produceState<List<PreviewBlock>>(
        initialValue = emptyList(),
        key1 = shouldRenderPreview,
        key2 = state.isLoading,
    ) {
        if (!shouldRenderPreview || state.isLoading) return@produceState
        snapshotFlow { viewModel.textFieldState.text.toString() }
            .distinctUntilChanged()
            .collect { raw ->
                value = withContext(Dispatchers.Default) {
                    MarkdownPreviewParser.parse(raw)
                }
            }
    }

    val navigateBack = {
        titleWasFocused = false
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        onBack()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.flushSave()
    }

    DisposableEffect(viewModel) {
        onDispose {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    LaunchedEffect(isActive) {
        if (!isActive) {
            titleWasFocused = false
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            viewModel.flushSave()
        }
    }

    LaunchedEffect(isPreviewPage) {
        if (isPreviewPage) {
            titleWasFocused = false
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            viewModel.commitTitleRename()
        }
    }

    LaunchedEffect(editorScrollState, toolbarScrollThresholdPx) {
        var anchor = editorScrollState.value
        snapshotFlow { editorScrollState.value }.collect { current ->
            when {
                current == 0 -> {
                    toolbarExpanded = true
                    anchor = 0
                }
                current - anchor > toolbarScrollThresholdPx -> {
                    toolbarExpanded = false
                    anchor = current
                }
                anchor - current > toolbarScrollThresholdPx -> {
                    toolbarExpanded = true
                    anchor = current
                }
            }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                EditorEvent.ReloadedFromSync -> launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar("Updated from remote")
                }
                is EditorEvent.ShowMessage -> launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(event.message)
                }
                is EditorEvent.OpenNote -> onOpenNote(event.vaultId, event.notePath)
                is EditorEvent.ScrollToHeading -> launch {
                    val target = event.headingText.trim()
                    val blockIndex = previewBlocks.indexOfFirst { block ->
                        block is PreviewBlock.Heading && block.plainText.equals(target, ignoreCase = true)
                    }
                    if (blockIndex >= 0) {
                        previewListState.animateScrollToItem(blockIndex + 1)
                    }
                }
                EditorEvent.Close -> onBack()
            }
        }
    }

    val modifiedConflict = state.externalChange as? ExternalFileChange.ModifiedOnDisk
    LaunchedEffect(modifiedConflict == null) {
        if (modifiedConflict == null) showCompareDialog = false
    }

    LaunchedEffect(state.notePath.value, state.isNewNote) {
        onNoteStateChanged(state.notePath.value, state.isNewNote)
    }

    LaunchedEffect(state.isLoading, state.isNewNote, state.loadError, isActive, isPreviewPage) {
        if (isActive && !isPreviewPage && !initialFocusApplied && !state.isLoading && state.isNewNote && state.loadError == null) {
            initialFocusApplied = true
            titleFocusRequester.requestFocus()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                    .padding(bottom = if (isPreviewPage) 16.dp else 76.dp),
            )
        },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = navigateBack) {
                        Icon(GitShardIcons.ArrowBack, contentDescription = "Back")
                    }
                },
                title = {
                    Column {
                        if (showTopBarTitle) {
                            Text(
                                text = state.displayTitle,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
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
                        hasExternalConflict = state.externalChange != null,
                        onRetry = viewModel::retrySave,
                        modifier = Modifier.padding(end = 2.dp),
                    )
                    IconButton(
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(if (isPreviewPage) PAGE_EDIT else PAGE_PREVIEW)
                            }
                        },
                        enabled = !state.isLoading && state.loadError == null,
                    ) {
                        Icon(
                            imageVector = if (isPreviewPage) GitShardIcons.Edit else GitShardIcons.Visibility,
                            contentDescription = if (isPreviewPage) "Edit mode" else "Preview mode",
                        )
                    }
                    IconButton(
                        onClick = {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            showInfoSheet = true
                        },
                        enabled = !state.isLoading && state.loadError == null,
                    ) {
                        Icon(GitShardIcons.Info, contentDescription = "Note info")
                    }
                    if (state.isSyncing) {
                        Box(
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .size(40.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            LoadingIndicator(modifier = Modifier.size(22.dp))
                        }
                    } else {
                        IconButton(
                            onClick = viewModel::syncNow,
                            enabled = !state.isLoading && state.loadError == null && state.externalChange == null,
                        ) {
                            Icon(GitShardIcons.Sync, contentDescription = "Sync now")
                        }
                    }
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
                state.isLoading -> LoadingIndicator(modifier = Modifier.align(Alignment.Center))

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
                    Column(modifier = Modifier.fillMaxSize()) {
                        AnimatedVisibility(
                            visible = state.externalChange != null,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically(),
                        ) {
                            state.externalChange?.let { change ->
                                ExternalChangeBanner(
                                    change = change,
                                    onCompare = { showCompareDialog = true },
                                    onReload = viewModel::resolveUseDiskVersion,
                                    onKeepLocal = viewModel::resolveKeepLocalVersion,
                                    onDiscard = viewModel::discardAndClose,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        }

                        HorizontalPager(
                            state = pagerState,
                            userScrollEnabled = isActive,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        ) { page ->
                            if (page == PAGE_EDIT) {
                                val fontSize = state.fontSizeSp.sp
                                val titleStyle = MaterialTheme.typography.headlineSmall.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                val textStyle = TextStyle(
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = fontSize,
                                    lineHeight = (state.fontSizeSp * 1.55f).sp,
                                    fontFamily = if (state.monospace) FontFamily.Monospace else FontFamily.Default,
                                )

                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(editorScrollState, enabled = isActive)
                                        .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 112.dp),
                                ) {
                                    BasicTextField(
                                        state = viewModel.titleFieldState,
                                        enabled = isActive,
                                        textStyle = titleStyle,
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        lineLimits = TextFieldLineLimits.SingleLine,
                                        keyboardOptions = KeyboardOptions(
                                            capitalization = KeyboardCapitalization.Sentences,
                                            imeAction = ImeAction.Next,
                                        ),
                                        onKeyboardAction = {
                                            viewModel.commitTitleRename()
                                            bodyFocusRequester.requestFocus()
                                        },
                                        decorator = { innerTextField ->
                                            Box(modifier = Modifier.fillMaxWidth()) {
                                                if (viewModel.titleFieldState.text.isEmpty()) {
                                                    Text(
                                                        text = "Title",
                                                        style = titleStyle.copy(
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                                        ),
                                                    )
                                                }
                                                innerTextField()
                                            }
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(titleFocusRequester)
                                            .onFocusChanged { focusState ->
                                                if (focusState.isFocused) {
                                                    titleWasFocused = true
                                                } else if (titleWasFocused) {
                                                    titleWasFocused = false
                                                    viewModel.commitTitleRename()
                                                }
                                            },
                                    )

                                    Spacer(modifier = Modifier.height(14.dp))

                                    BasicTextField(
                                        state = viewModel.textFieldState,
                                        enabled = isActive,
                                        inputTransformation = MarkdownEditActions.smartEnterTransformation,
                                        textStyle = textStyle,
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        lineLimits = TextFieldLineLimits.MultiLine(),
                                        decorator = { innerTextField ->
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .defaultMinSize(minHeight = 360.dp),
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
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(bodyFocusRequester),
                                    )
                                }
                            } else {
                                MarkdownPreview(
                                    title = state.displayTitle,
                                    blocks = previewBlocks,
                                    fontSizeSp = state.fontSizeSp,
                                    monospace = state.monospace,
                                    listState = previewListState,
                                    onToggleTask = viewModel::toggleTaskInPreview,
                                    onWikilinkClick = viewModel::openWikilink,
                                )
                            }
                        }
                    }

                    if (!isPreviewPage) {
                        EditBottomChrome(
                            viewModel = viewModel,
                            toolbarExpanded = toolbarExpanded,
                            onToggleToolbarExpanded = { toolbarExpanded = !toolbarExpanded },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    }
                }
            }
        }
    }

    if (showInfoSheet) {
        val backlinks by viewModel.backlinks.collectAsStateWithLifecycle()
        val rawText = viewModel.textFieldState.text.toString()
        val parsedNote by produceState<ParsedNote?>(initialValue = null, key1 = rawText) {
            value = withContext(Dispatchers.Default) {
                BaseParser().parse(rawText)
            }
        }
        NoteInfoSheet(
            title = state.displayTitle,
            folderPath = state.folderSubtitle,
            charCount = rawText.length,
            parsedNote = parsedNote,
            backlinks = backlinks,
            onSelectHeading = { heading ->
                showInfoSheet = false
                if (isPreviewPage) {
                    val blockIndex = previewBlocks.indexOfFirst { block ->
                        block is PreviewBlock.Heading && block.lineNumber == heading.lineNumber
                    }
                    if (blockIndex >= 0) {
                        scope.launch { previewListState.animateScrollToItem(blockIndex + 1) }
                    }
                } else {
                    val offset = MarkdownEditActions.lineStartOffset(
                        viewModel.textFieldState.text.toString(),
                        heading.lineNumber,
                    )
                    viewModel.textFieldState.edit { selection = TextRange(offset) }
                    bodyFocusRequester.requestFocus()
                }
            },
            onOpenBacklink = { backlink ->
                showInfoSheet = false
                viewModel.flushSave()
                onOpenNote(state.vaultId, backlink.sourcePath)
            },
            onDismiss = { showInfoSheet = false },
        )
    }

    if (showCompareDialog && modifiedConflict != null) {
        ExternalConflictCompareDialog(
            localText = viewModel.textFieldState.text.toString(),
            diskText = modifiedConflict.diskContent,
            hasGitConflictMarkers = modifiedConflict.hasGitConflictMarkers,
            onDismiss = { showCompareDialog = false },
            onUseDisk = {
                showCompareDialog = false
                viewModel.resolveUseDiskVersion()
            },
            onKeepLocal = {
                showCompareDialog = false
                viewModel.resolveKeepLocalVersion()
            },
        )
    }
}

@Composable
private fun EditBottomChrome(
    viewModel: EditorViewModel,
    toolbarExpanded: Boolean,
    onToggleToolbarExpanded: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val suggestions by viewModel.wikilinkSuggestions.collectAsStateWithLifecycle()
    val undoState = viewModel.textFieldState.undoState

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        AnimatedVisibility(
            visible = suggestions.isNotEmpty(),
            enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
            exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom),
        ) {
            WikilinkSuggestionStrip(
                suggestions = suggestions,
                onSelect = viewModel::insertWikilinkSuggestion,
            )
        }

        HorizontalFloatingToolbar(
            expanded = toolbarExpanded,
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
            floatingActionButton = {
                FloatingActionButton(
                    onClick = onToggleToolbarExpanded,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = if (toolbarExpanded) {
                            GitShardIcons.KeyboardArrowDown
                        } else {
                            GitShardIcons.KeyboardArrowUp
                        },
                        contentDescription = if (toolbarExpanded) "Collapse toolbar" else "Expand toolbar",
                    )
                }
            },
        ) {
            IconButton(onClick = { undoState.undo() }, enabled = undoState.canUndo) {
                Icon(GitShardIcons.Undo, contentDescription = "Undo")
            }
            IconButton(onClick = { undoState.redo() }, enabled = undoState.canRedo) {
                Icon(GitShardIcons.Redo, contentDescription = "Redo")
            }
            IconButton(onClick = { MarkdownEditActions.toggleLinePrefix(viewModel.textFieldState, "## ") }) {
                Icon(GitShardIcons.Heading, contentDescription = "Heading")
            }
            IconButton(onClick = { MarkdownEditActions.toggleLinePrefix(viewModel.textFieldState, "- [ ] ") }) {
                Icon(GitShardIcons.CheckBox, contentDescription = "Task")
            }
            IconButton(onClick = { MarkdownEditActions.wrapSelection(viewModel.textFieldState, "**") }) {
                Icon(GitShardIcons.FormatBold, contentDescription = "Bold")
            }
            IconButton(onClick = { MarkdownEditActions.wrapSelection(viewModel.textFieldState, "*") }) {
                Icon(GitShardIcons.FormatItalic, contentDescription = "Italic")
            }
            IconButton(onClick = { MarkdownEditActions.wrapSelection(viewModel.textFieldState, "[[", "]]") }) {
                Icon(GitShardIcons.Link, contentDescription = "Wikilink")
            }
            IconButton(onClick = { MarkdownEditActions.wrapSelection(viewModel.textFieldState, "`") }) {
                Icon(GitShardIcons.Code, contentDescription = "Inline code")
            }
            IconButton(onClick = { MarkdownEditActions.indentLines(viewModel.textFieldState) }) {
                Icon(GitShardIcons.FormatIndentIncrease, contentDescription = "Indent")
            }
            IconButton(onClick = { MarkdownEditActions.outdentLines(viewModel.textFieldState) }) {
                Icon(GitShardIcons.FormatIndentDecrease, contentDescription = "Outdent")
            }
        }
    }
}

@Composable
private fun WikilinkSuggestionStrip(
    suggestions: List<NoteEntity>,
    onSelect: (NoteEntity) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        shadowElevation = 3.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(items = suggestions, key = { it.path }) { note ->
                Surface(
                    onClick = { onSelect(note) },
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                        Text(
                            text = note.title,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (note.folderPath.isNotEmpty()) {
                            Text(
                                text = note.folderPath,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExternalChangeBanner(
    change: ExternalFileChange,
    onCompare: () -> Unit,
    onReload: () -> Unit,
    onKeepLocal: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(imageVector = GitShardIcons.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(
                    text = when (change) {
                        is ExternalFileChange.ModifiedOnDisk -> if (change.hasGitConflictMarkers) {
                            "Sync produced a merge conflict. Autosave is paused."
                        } else {
                            "Note changed during sync. Autosave is paused."
                        }
                        ExternalFileChange.DeletedOnDisk ->
                            "Note was removed during sync. Autosave is paused."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                when (change) {
                    is ExternalFileChange.ModifiedOnDisk -> {
                        TextButton(onClick = onCompare) {
                            Text("Compare", color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                        TextButton(onClick = onReload) {
                            Text("Reload", color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                        TextButton(onClick = onKeepLocal) {
                            Text("Overwrite", color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                    }

                    ExternalFileChange.DeletedOnDisk -> {
                        TextButton(onClick = onDiscard) {
                            Text("Discard", color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                        TextButton(onClick = onKeepLocal) {
                            Text("Restore", color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExternalConflictCompareDialog(
    localText: String,
    diskText: String,
    hasGitConflictMarkers: Boolean,
    onDismiss: () -> Unit,
    onUseDisk: () -> Unit,
    onKeepLocal: () -> Unit,
) {
    val diskLines = remember(diskText) { previewLines(diskText) }
    val localLines = remember(localText) { previewLines(localText) }
    val codeStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    val blockColor = MaterialTheme.colorScheme.surfaceContainerHigh

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Compare versions") },
        text = {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                item(key = "disk_header") {
                    Text(
                        text = if (hasGitConflictMarkers) "On disk (with conflict markers)" else "Synced version on disk",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                itemsIndexed(items = diskLines, key = { index, _ -> "disk_$index" }) { index, line ->
                    VersionPreviewLine(line, index, diskLines.size, codeStyle, blockColor)
                }
                item(key = "local_header") {
                    Text(
                        text = "Your unsaved edits",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                    )
                }
                itemsIndexed(items = localLines, key = { index, _ -> "local_$index" }) { index, line ->
                    VersionPreviewLine(line, index, localLines.size, codeStyle, blockColor)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onUseDisk) { Text("Reload disk") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onKeepLocal) { Text("Keep mine") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun VersionPreviewLine(
    line: String,
    index: Int,
    totalLines: Int,
    style: TextStyle,
    containerColor: Color,
) {
    val shape = when {
        totalLines == 1 -> RoundedCornerShape(12.dp)
        index == 0 -> RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
        index == totalLines - 1 -> RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp)
        else -> RectangleShape
    }
    val topPadding = if (index == 0) 10.dp else 1.dp
    val bottomPadding = if (index == totalLines - 1) 10.dp else 1.dp
    Text(
        text = line,
        style = style,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .background(containerColor, shape)
            .padding(start = 12.dp, end = 12.dp, top = topPadding, bottom = bottomPadding),
    )
}

private const val MAX_PREVIEW_LINE_CHARS = 500

private fun previewLines(text: String): List<String> {
    if (text.isEmpty()) return listOf("(empty)")
    return text.split('\n').map { raw ->
        val line = raw.trimEnd('\r')
        when {
            line.isEmpty() -> " "
            line.length > MAX_PREVIEW_LINE_CHARS -> line.take(MAX_PREVIEW_LINE_CHARS) + "…"
            else -> line
        }
    }
}

@Composable
private fun SaveStateLabel(
    saveState: EditorSaveState,
    hasExternalConflict: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (label, color) = when {
        hasExternalConflict -> "Conflict" to MaterialTheme.colorScheme.error
        saveState == EditorSaveState.SAVING -> "Saving…" to MaterialTheme.colorScheme.onSurfaceVariant
        saveState == EditorSaveState.ERROR -> "Retry save" to MaterialTheme.colorScheme.error
        saveState == EditorSaveState.DIRTY -> "Editing" to MaterialTheme.colorScheme.onSurfaceVariant
        else -> return
    }
    val labelModifier = if (!hasExternalConflict && saveState == EditorSaveState.ERROR) {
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
