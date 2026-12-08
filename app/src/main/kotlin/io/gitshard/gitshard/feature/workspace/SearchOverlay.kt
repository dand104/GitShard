package io.gitshard.gitshard.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExpandedFullScreenSearchBar
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SearchBarValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import io.gitshard.gitshard.data.db.dao.TagCount
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.ui.components.GitShardIcons
import io.gitshard.gitshard.ui.components.groupedItemShape

@Composable
internal fun SearchOverlay(
    searchState: SearchUiState,
    tags: List<TagCount>,
    onQueryChange: (String) -> Unit,
    onToggleTag: (String) -> Unit,
    onOpenNote: (NoteEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val searchBarState = rememberSearchBarState(initialValue = SearchBarValue.Expanded)
    val textFieldState = rememberTextFieldState(initialText = searchState.query)
    val focusRequester = remember { FocusRequester() }
    val bottomInset = WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues().calculateBottomPadding()

    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }.collect(onQueryChange)
    }

    LaunchedEffect(searchBarState.currentValue) {
        if (searchBarState.currentValue == SearchBarValue.Collapsed) {
            onDismiss()
        }
    }

    ExpandedFullScreenSearchBar(
        state = searchBarState,
        inputField = {
            LaunchedEffect(Unit) {
                focusRequester.requestFocus()
            }
            SearchBarDefaults.InputField(
                textFieldState = textFieldState,
                searchBarState = searchBarState,
                onSearch = {},
                placeholder = { Text("Search notes") },
                leadingIcon = {
                    IconButton(onClick = onDismiss) {
                        Icon(GitShardIcons.ArrowBack, contentDescription = "Close search")
                    }
                },
                trailingIcon = {
                    if (textFieldState.text.isNotEmpty()) {
                        IconButton(onClick = { textFieldState.clearText() }) {
                            Icon(GitShardIcons.Close, contentDescription = "Clear")
                        }
                    }
                },
                modifier = Modifier.focusRequester(focusRequester),
            )
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        if (tags.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(tags.take(15), key = { it.tag }) { tagCount ->
                    FilterChip(
                        selected = searchState.selectedTag == tagCount.tag,
                        onClick = { onToggleTag(tagCount.tag) },
                        label = { Text("#${tagCount.tag}") },
                    )
                }
            }
        }

        val hasCriteria = searchState.query.isNotBlank() || searchState.selectedTag != null
        when {
            !hasCriteria -> Unit
            searchState.results.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No matches",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = 12.dp,
                        end = 12.dp,
                        top = 4.dp,
                        bottom = bottomInset + 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    itemsIndexed(
                        items = searchState.results,
                        key = { _, note -> "search:${note.path}" },
                    ) { index, note ->
                        NoteRowSurface(
                            note = note,
                            shape = groupedItemShape(index, searchState.results.size),
                            showFavoriteStar = false,
                            showFolderSubtitle = true,
                            onClick = { onOpenNote(note) },
                        )
                    }
                }
            }
        }
    }
}
