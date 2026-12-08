package io.gitshard.gitshard.data

import androidx.room.withTransaction
import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.db.VaultDatabase
import io.gitshard.gitshard.data.db.entity.NoteEntity
import io.gitshard.gitshard.data.db.entity.NoteFtsEntity
import io.gitshard.gitshard.data.db.entity.NoteLinkEntity
import io.gitshard.gitshard.data.db.entity.NotePropertyEntity
import io.gitshard.gitshard.data.db.entity.NoteTagEntity
import io.gitshard.gitshard.data.db.entity.NoteTaskEntity
import io.gitshard.gitshard.data.db.entity.VaultIndexMetaEntity
import io.gitshard.gitshard.markdown.BaseParser
import io.gitshard.gitshard.markdown.LinkResolution
import io.gitshard.gitshard.markdown.VaultPathIndex
import io.gitshard.gitshard.markdown.WikilinkResolver
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class IndexSyncReport(
    val indexedCount: Int = 0,
    val deletedCount: Int = 0,
    val unchangedCount: Int = 0,
    val relinkedCount: Int = 0,
)

class VaultIndexer(
    private val database: VaultDatabase,
    private val storage: VaultStorage,
    private val lockManager: VaultLockManager = VaultLockManager(),
    private val parser: BaseParser = BaseParser(),
    private val dispatchers: AppDispatchers = AppDispatchers(),
) {
    private val vaultLocks = ConcurrentHashMap<String, Mutex>()
    private val cachedPathsByVault = ConcurrentHashMap<String, MutableSet<VaultPath>>()
    private val noteDao = database.noteDao()
    private val graphDao = database.graphDao()

    suspend fun syncWithDisk(vaultId: String, vaultRoot: File): IndexSyncReport =
        lockManager.withWorkTreeLock(vaultId) {
            withVaultLock(vaultId) {
                val scan = storage.scanVault(vaultRoot)
                val diskAllPaths = scan.allPaths.toHashSet()
                val previousAllPaths = cachedPathsByVault[vaultId]
                val currentAttachmentsHash = computeAttachmentsHash(diskAllPaths)
                val storedAttachmentsHash = noteDao.getAttachmentsHash(vaultId)
                val attachmentsHashChanged = storedAttachmentsHash != currentAttachmentsHash

                val existingByPath = noteDao.getSyncMeta(vaultId).associateBy { it.path }
                val diskByPath = scan.markdownFiles.associateBy { it.path.value }

                val deletedPaths = existingByPath.keys.filter { it !in diskByPath }
                val changedEntries = ArrayList<VaultFileEntry>()
                val addedMarkdownPaths = ArrayList<VaultPath>()
                var unchangedCount = 0

                for (entry in scan.markdownFiles) {
                    val cached = existingByPath[entry.path.value]
                    if (cached == null) {
                        addedMarkdownPaths.add(entry.path)
                        changedEntries.add(entry)
                    } else if (cached.lastModified != entry.lastModified || cached.fileSize != entry.fileSize) {
                        changedEntries.add(entry)
                    } else {
                        unchangedCount++
                    }
                }

                val pathIndex = VaultPathIndex(scan.allPaths)
                val prepared = changedEntries.mapNotNull { entry ->
                    val content = storage.readTextOrNull(vaultRoot, entry.path) ?: return@mapNotNull null
                    prepareNoteData(vaultId, entry, content, pathIndex)
                }

                val reconcileMode = when {
                    previousAllPaths == null -> {
                        when {
                            existingByPath.isEmpty() -> LinkReconcileMode.None
                            attachmentsHashChanged -> LinkReconcileMode.Full
                            else -> {
                                val delta = LinkedHashSet<VaultPath>(addedMarkdownPaths.size + deletedPaths.size).apply {
                                    addAll(addedMarkdownPaths)
                                    deletedPaths.mapNotNullTo(this, VaultPath::ofOrNull)
                                }
                                if (delta.isEmpty()) LinkReconcileMode.None else LinkReconcileMode.Targeted(delta)
                            }
                        }
                    }
                    else -> {
                        val delta = LinkedHashSet<VaultPath>()
                        for (path in diskAllPaths) {
                            if (path !in previousAllPaths) delta.add(path)
                        }
                        for (path in previousAllPaths) {
                            if (path !in diskAllPaths) delta.add(path)
                        }
                        delta.addAll(addedMarkdownPaths)
                        deletedPaths.mapNotNullTo(delta, VaultPath::ofOrNull)
                        if (delta.isEmpty()) LinkReconcileMode.None else LinkReconcileMode.Targeted(delta)
                    }
                }

                val relinkedCount = commitBatch(
                    vaultId = vaultId,
                    toDelete = deletedPaths,
                    prepared = prepared,
                    pathIndex = pathIndex,
                    reconcileMode = reconcileMode,
                    attachmentsHashToPersist = if (attachmentsHashChanged) currentAttachmentsHash else null,
                )
                cachedPathsByVault[vaultId] = diskAllPaths.toMutableSet()

                IndexSyncReport(
                    indexedCount = prepared.size,
                    deletedCount = deletedPaths.size,
                    unchangedCount = unchangedCount,
                    relinkedCount = relinkedCount,
                )
            }
        }

    suspend fun indexSingleFile(
        vaultId: String,
        vaultRoot: File,
        path: VaultPath,
        knownContent: String? = null,
    ): IndexSyncReport = withVaultLock(vaultId) {
        if (path.isHidden) return@withVaultLock IndexSyncReport()

        val wasCold = !cachedPathsByVault.containsKey(vaultId)
        val nextPaths = getOrScanPathsSnapshot(vaultId, vaultRoot)
        val entry = storage.stat(vaultRoot, path)
        val cacheMutated = if (entry == null) nextPaths.remove(path) else nextPaths.add(path)
        val pathIndex = VaultPathIndex(nextPaths)

        if (!path.isMarkdown) {
            val reconcileMode = if (wasCold || cacheMutated) {
                LinkReconcileMode.Targeted(setOf(path))
            } else {
                LinkReconcileMode.None
            }
            val attachmentsHashToPersist = if (!wasCold && cacheMutated) {
                computeAttachmentsHash(nextPaths)
            } else {
                null
            }
            val relinked = commitBatch(
                vaultId = vaultId,
                toDelete = emptyList(),
                prepared = emptyList(),
                pathIndex = pathIndex,
                reconcileMode = reconcileMode,
                attachmentsHashToPersist = attachmentsHashToPersist,
            )
            cachedPathsByVault[vaultId] = nextPaths
            return@withVaultLock IndexSyncReport(relinkedCount = relinked)
        }

        val existedInDb = noteDao.getFtsRowId(vaultId, path.value) != null
        if (entry == null) {
            if (!existedInDb) {
                cachedPathsByVault[vaultId] = nextPaths
                return@withVaultLock IndexSyncReport()
            }
            val relinked = commitBatch(
                vaultId = vaultId,
                toDelete = listOf(path.value),
                prepared = emptyList(),
                pathIndex = pathIndex,
                reconcileMode = LinkReconcileMode.Targeted(setOf(path)),
            )
            cachedPathsByVault[vaultId] = nextPaths
            return@withVaultLock IndexSyncReport(deletedCount = 1, relinkedCount = relinked)
        }

        val content = knownContent ?: storage.readTextOrNull(vaultRoot, path)
        ?: return@withVaultLock IndexSyncReport()
        val prepared = prepareNoteData(vaultId, entry, content, pathIndex)
        val reconcileMode = if (!existedInDb || cacheMutated) {
            LinkReconcileMode.Targeted(setOf(path))
        } else {
            LinkReconcileMode.None
        }
        val relinked = commitBatch(
            vaultId = vaultId,
            toDelete = emptyList(),
            prepared = listOf(prepared),
            pathIndex = pathIndex,
            reconcileMode = reconcileMode,
        )
        cachedPathsByVault[vaultId] = nextPaths

        IndexSyncReport(indexedCount = 1, relinkedCount = relinked)
    }

    suspend fun reindexPaths(
        vaultId: String,
        vaultRoot: File,
        paths: Collection<VaultPath>,
    ): IndexSyncReport = withVaultLock(vaultId) {
        val visiblePaths = paths.filterNot { it.isHidden }.distinct()
        if (visiblePaths.isEmpty()) return@withVaultLock IndexSyncReport()

        val wasCold = !cachedPathsByVault.containsKey(vaultId)
        val nextPaths = getOrScanPathsSnapshot(vaultId, vaultRoot)
        val entriesByPath = LinkedHashMap<VaultPath, VaultFileEntry?>(visiblePaths.size)
        val changedTopology = LinkedHashSet<VaultPath>()
        var attachmentsMutated = false

        for (path in visiblePaths) {
            val entry = storage.stat(vaultRoot, path)
            entriesByPath[path] = entry
            val mutated = if (entry == null) nextPaths.remove(path) else nextPaths.add(path)
            if (mutated || (wasCold && !path.isMarkdown)) {
                changedTopology.add(path)
            }
            if (mutated && !path.isMarkdown) {
                attachmentsMutated = true
            }
        }

        val pathIndex = VaultPathIndex(nextPaths)
        val existingPathsInDb = noteDao.getAllPaths(vaultId).toHashSet()
        val toDelete = ArrayList<String>()
        val prepared = ArrayList<PreparedNoteIndex>()

        for ((path, entry) in entriesByPath) {
            if (!path.isMarkdown) continue
            val existed = path.value in existingPathsInDb
            if (entry == null) {
                if (existed) {
                    toDelete.add(path.value)
                    changedTopology.add(path)
                }
            } else {
                if (!existed) changedTopology.add(path)
                val content = storage.readTextOrNull(vaultRoot, path) ?: continue
                prepared.add(prepareNoteData(vaultId, entry, content, pathIndex))
            }
        }

        val reconcileMode = if (changedTopology.isEmpty()) {
            LinkReconcileMode.None
        } else {
            LinkReconcileMode.Targeted(changedTopology)
        }

        val attachmentsHashToPersist = if (!wasCold && attachmentsMutated) {
            computeAttachmentsHash(nextPaths)
        } else {
            null
        }

        val relinked = commitBatch(
            vaultId = vaultId,
            toDelete = toDelete,
            prepared = prepared,
            pathIndex = pathIndex,
            reconcileMode = reconcileMode,
            attachmentsHashToPersist = attachmentsHashToPersist,
        )
        cachedPathsByVault[vaultId] = nextPaths

        IndexSyncReport(
            indexedCount = prepared.size,
            deletedCount = toDelete.size,
            relinkedCount = relinked,
        )
    }

    suspend fun clearVaultIndex(vaultId: String) {
        val mutex = vaultLocks[vaultId]
        if (mutex != null) {
            mutex.withLock {
                cachedPathsByVault.remove(vaultId)
                noteDao.deleteVaultIndex(vaultId)
                vaultLocks.remove(vaultId, mutex)
            }
        } else {
            cachedPathsByVault.remove(vaultId)
            noteDao.deleteVaultIndex(vaultId)
        }
    }

    private suspend fun getOrScanPathsSnapshot(vaultId: String, vaultRoot: File): MutableSet<VaultPath> {
        cachedPathsByVault[vaultId]?.let { return it.toMutableSet() }
        return storage.scanVault(vaultRoot).allPaths.toMutableSet()
    }

    private suspend fun commitBatch(
        vaultId: String,
        toDelete: List<String>,
        prepared: List<PreparedNoteIndex>,
        pathIndex: VaultPathIndex,
        reconcileMode: LinkReconcileMode,
        attachmentsHashToPersist: String? = null,
    ): Int {
        if (toDelete.isEmpty() &&
            prepared.isEmpty() &&
            reconcileMode == LinkReconcileMode.None &&
            attachmentsHashToPersist == null
        ) {
            return 0
        }

        val reindexedSet = prepared.mapTo(HashSet(prepared.size)) { it.note.path }
        var relinkedCount = 0
        database.withTransaction {
            for (deletedPath in toDelete) {
                noteDao.deleteNote(vaultId, deletedPath)
            }
            for (data in prepared) {
                noteDao.replaceNoteIndex(
                    note = data.note,
                    fts = data.fts,
                    links = data.links,
                    tags = data.tags,
                    tasks = data.tasks,
                    properties = data.properties,
                )
            }
            if (reconcileMode != LinkReconcileMode.None) {
                relinkedCount = reconcileLinksInTransaction(
                    vaultId = vaultId,
                    pathIndex = pathIndex,
                    skipSourcePaths = reindexedSet,
                    reconcileMode = reconcileMode,
                )
            }
            if (attachmentsHashToPersist != null) {
                noteDao.upsertIndexMeta(VaultIndexMetaEntity(vaultId, attachmentsHashToPersist))
            }
        }
        return relinkedCount
    }

    private suspend fun prepareNoteData(
        vaultId: String,
        entry: VaultFileEntry,
        content: String,
        pathIndex: VaultPathIndex,
    ): PreparedNoteIndex = withContext(dispatchers.default) {
        val parsed = parser.parse(content)
        val fileTitle = entry.path.nameWithoutExtension
        val ftsTitle = parsed.title
            ?.takeIf { it.isNotBlank() && !it.equals(fileTitle, ignoreCase = true) }
            ?.let { "$fileTitle\n$it" }
            ?: fileTitle
        val wordCount = countWords(parsed.searchableBody)

        val note = NoteEntity(
            vaultId = vaultId,
            path = entry.path.value,
            folderPath = entry.path.folderPath,
            name = entry.path.name,
            title = fileTitle,
            snippet = parsed.snippet,
            lastModified = entry.lastModified,
            fileSize = entry.fileSize,
            wordCount = wordCount,
        )

        val fts = NoteFtsEntity(
            path = entry.path.value,
            title = ftsTitle,
            headings = parsed.headings.joinToString("\n") { it.text },
            aliases = parsed.frontmatter.aliases.joinToString("\n"),
            tags = parsed.tags.joinToString(" "),
            body = parsed.searchableBody,
        )

        val links = parsed.links.map { link ->
            val resolved = resolveTargetPath(entry.path, link.targetNote, link.subpath, pathIndex)
            NoteLinkEntity(
                vaultId = vaultId,
                sourcePath = entry.path.value,
                rawTarget = link.rawTarget,
                targetNote = link.targetNote,
                targetNameLower = WikilinkResolver.normalizeTargetName(link.targetNote),
                resolvedTargetPath = resolved,
                subpath = link.subpath,
                alias = link.alias,
                isEmbed = link.isEmbed,
                lineNumber = link.lineNumber,
            )
        }

        val tags = parsed.tags.map { tag ->
            NoteTagEntity(vaultId = vaultId, notePath = entry.path.value, tag = tag)
        }

        val tasks = parsed.tasks.map { task ->
            NoteTaskEntity(
                vaultId = vaultId,
                notePath = entry.path.value,
                lineNumber = task.lineNumber,
                text = task.text,
                statusChar = task.statusChar.toString(),
                isCompleted = task.isCompleted,
                dueDate = task.dueDate?.toString(),
                tagsPacked = NoteTaskEntity.packTags(task.tags),
            )
        }

        val properties = parsed.frontmatter.properties.map { prop ->
            NotePropertyEntity(
                vaultId = vaultId,
                notePath = entry.path.value,
                key = prop.key,
                keyLower = prop.key.lowercase(),
                value = prop.value,
            )
        }

        PreparedNoteIndex(note, fts, links, tags, tasks, properties)
    }

    private suspend fun reconcileLinksInTransaction(
        vaultId: String,
        pathIndex: VaultPathIndex,
        skipSourcePaths: Set<String>,
        reconcileMode: LinkReconcileMode,
    ): Int {
        val candidateLinks = when (reconcileMode) {
            LinkReconcileMode.None -> return 0
            LinkReconcileMode.Full -> graphDao.getAllLinks(vaultId)
            is LinkReconcileMode.Targeted -> {
                if (reconcileMode.paths.isEmpty()) return 0
                val changedPathValues = reconcileMode.paths.map { it.value }
                val changedNames = LinkedHashSet<String>(reconcileMode.paths.size * 2).apply {
                    for (path in reconcileMode.paths) {
                        add(WikilinkResolver.normalizeTargetName(path.name))
                        if (path.isMarkdown) {
                            add(WikilinkResolver.normalizeTargetName(path.nameWithoutExtension))
                        }
                    }
                }.toList()

                if (changedPathValues.size + changedNames.size > MAX_TARGETED_BIND_ARGS) {
                    graphDao.getAllLinks(vaultId)
                } else {
                    graphDao.getAffectedLinks(vaultId, changedPathValues, changedNames)
                }
            }
        }

        var updated = 0
        for (link in candidateLinks) {
            if (link.sourcePath in skipSourcePaths) continue
            val source = VaultPath.ofOrNull(link.sourcePath) ?: continue
            val resolved = resolveTargetPath(source, link.targetNote, link.subpath, pathIndex)
            if (resolved != link.resolvedTargetPath) {
                graphDao.updateResolvedTarget(link.id, resolved)
                updated++
            }
        }
        return updated
    }

    private fun resolveTargetPath(
        sourcePath: VaultPath,
        targetNote: String,
        subpath: String?,
        pathIndex: VaultPathIndex,
    ): String? = when (val resolution = WikilinkResolver.resolve(sourcePath, targetNote, subpath, pathIndex)) {
        is LinkResolution.Resolved -> resolution.path.value
        is LinkResolution.SelfHeading -> resolution.path.value
        is LinkResolution.Unresolved -> null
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

    private fun computeAttachmentsHash(paths: Collection<VaultPath>): String {
        val attachments = ArrayList<String>()
        for (path in paths) {
            if (!path.isMarkdown) attachments.add(path.value)
        }
        if (attachments.isEmpty()) return ""
        attachments.sort()
        val digest = MessageDigest.getInstance("SHA-256")
        for (path in attachments) {
            digest.update(path.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun <T> withVaultLock(vaultId: String, block: suspend () -> T): T {
        val mutex = vaultLocks.computeIfAbsent(vaultId) { Mutex() }
        return mutex.withLock { block() }
    }

    private sealed interface LinkReconcileMode {
        data object None : LinkReconcileMode
        data class Targeted(val paths: Set<VaultPath>) : LinkReconcileMode
        data object Full : LinkReconcileMode
    }

    private data class PreparedNoteIndex(
        val note: NoteEntity,
        val fts: NoteFtsEntity,
        val links: List<NoteLinkEntity>,
        val tags: List<NoteTagEntity>,
        val tasks: List<NoteTaskEntity>,
        val properties: List<NotePropertyEntity>,
    )

    private companion object {
        const val MAX_TARGETED_BIND_ARGS = 400
    }
}
