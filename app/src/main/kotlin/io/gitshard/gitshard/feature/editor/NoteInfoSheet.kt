package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.gitshard.gitshard.data.db.dao.BacklinkItem
import io.gitshard.gitshard.markdown.NoteHeading
import io.gitshard.gitshard.markdown.ParsedNote
import io.gitshard.gitshard.ui.components.GitShardIcons
import io.gitshard.gitshard.ui.components.groupedItemShape

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NoteInfoSheet(
    title: String,
    folderPath: String,
    charCount: Int,
    parsedNote: ParsedNote?,
    backlinks: List<BacklinkItem>,
    onSelectHeading: (NoteHeading) -> Unit,
    onOpenBacklink: (BacklinkItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val wordCount = remember(parsedNote) {
        parsedNote?.searchableBody?.let(::countWords) ?: 0
    }
    val readMinutes = remember(wordCount) {
        if (wordCount == 0) 0 else ((wordCount + 199) / 200).coerceAtLeast(1)
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 600.dp)
                .navigationBarsPadding(),
        ) {
            item(key = "header") {
                Column(modifier = Modifier.padding(bottom = 12.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (folderPath.isNotEmpty()) {
                        Text(
                            text = folderPath,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatChip(label = "$wordCount words")
                        StatChip(label = "$charCount chars")
                        if (readMinutes > 0) StatChip(label = "~$readMinutes min read")
                        parsedNote?.tasks?.takeIf { it.isNotEmpty() }?.let { tasks ->
                            val open = tasks.count { !it.isCompleted }
                            StatChip(label = "$open/${tasks.size} open tasks")
                        }
                    }
                }
            }

            if (parsedNote == null) {
                item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        LoadingIndicator(modifier = Modifier.size(28.dp))
                    }
                }
            } else {
                val properties = parsedNote.frontmatter.properties
                if (properties.isNotEmpty()) {
                    item(key = "props_header") {
                        InfoSectionTitle("Properties (${properties.size})")
                    }
                    itemsIndexed(
                        items = properties,
                        key = { index, prop -> "prop_${prop.key}_$index" },
                    ) { index, prop ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = groupedItemShape(index, properties.size, outerRadius = 18.dp, innerRadius = 4.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = prop.key,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(0.4f),
                                )
                                Text(
                                    text = prop.value,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(0.6f),
                                )
                            }
                        }
                    }
                }

                if (parsedNote.tags.isNotEmpty()) {
                    item(key = "tags_section") {
                        Column(modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)) {
                            InfoSectionTitle("Tags (${parsedNote.tags.size})")
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.padding(top = 4.dp),
                            ) {
                                parsedNote.tags.forEach { tag ->
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = CircleShape,
                                    ) {
                                        Text(
                                            text = "#$tag",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "outline_header") {
                    InfoSectionTitle(
                        text = if (parsedNote.headings.isEmpty()) "Outline" else "Outline (${parsedNote.headings.size})",
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                if (parsedNote.headings.isEmpty()) {
                    item(key = "outline_empty") { MutedPlaceholder("No headings in this note") }
                } else {
                    val headings = parsedNote.headings
                    itemsIndexed(
                        items = headings,
                        key = { index, heading -> "heading_${heading.lineNumber}_$index" },
                    ) { index, heading ->
                        val indentDp = ((heading.level - 1).coerceIn(0, 4) * 14).dp
                        Surface(
                            onClick = { onSelectHeading(heading) },
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = groupedItemShape(index, headings.size, outerRadius = 18.dp, innerRadius = 4.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp + indentDp, end = 14.dp, top = 12.dp, bottom = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "H${heading.level}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = heading.text,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (heading.level <= 2) FontWeight.Medium else FontWeight.Normal,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            item(key = "backlinks_header") {
                InfoSectionTitle(
                    text = if (backlinks.isEmpty()) "Backlinks" else "Backlinks (${backlinks.size})",
                    modifier = Modifier.padding(top = 14.dp),
                )
            }

            if (backlinks.isEmpty()) {
                item(key = "backlinks_empty") { MutedPlaceholder("No notes link here yet") }
            } else {
                itemsIndexed(
                    items = backlinks,
                    key = { index, item -> "bl_${item.sourcePath}_${item.lineNumber}_$index" },
                ) { index, item ->
                    Surface(
                        onClick = { onOpenBacklink(item) },
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = groupedItemShape(index, backlinks.size, outerRadius = 18.dp, innerRadius = 4.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.sourceTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (item.sourceSnippet.isNotEmpty()) {
                                    Text(
                                        text = item.sourceSnippet,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Icon(
                                imageVector = GitShardIcons.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatChip(label: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = CircleShape) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun InfoSectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 4.dp, bottom = 6.dp),
    )
}

@Composable
private fun MutedPlaceholder(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
    )
}

private fun countWords(text: String): Int {
    var count = 0
    var inWord = false
    for (ch in text) {
        if (ch.isLetterOrDigit()) {
            if (!inWord) {
                count++
                inWord = true
            }
        } else {
            inWord = false
        }
    }
    return count
}
