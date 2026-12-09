package io.gitshard.gitshard.data

import io.gitshard.gitshard.core.VaultLockManager
import io.gitshard.gitshard.core.VaultMutationKind
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.prefs.NewFileLocation
import io.gitshard.gitshard.data.prefs.NoteConfigStore
import io.gitshard.gitshard.data.prefs.TemplatesConfig
import io.gitshard.gitshard.data.prefs.VaultConfig
import io.gitshard.gitshard.data.prefs.VaultRegistryStore
import io.gitshard.gitshard.markdown.TaskLineMutator
import io.gitshard.gitshard.markdown.TaskMutationResult
import io.gitshard.gitshard.markdown.TemplateExpander
import kotlinx.coroutines.CancellationException
import java.io.File
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class DailyNoteResult(
    val path: VaultPath,
    val created: Boolean,
)

sealed interface SaveNoteResult {
    data class Saved(val entry: VaultFileEntry) : SaveNoteResult
    data class Conflict(val diskContent: String) : SaveNoteResult
    data object DeletedExternally : SaveNoteResult
}

class NoteService internal constructor(
    private val vaultRegistry: VaultRegistryStore,
    private val storage: VaultStorage,
    private val indexSingleFile: suspend (vaultId: String, vaultRoot: File, path: VaultPath, knownContent: String?) -> Unit,
    private val reindexPaths: suspend (vaultId: String, vaultRoot: File, paths: Collection<VaultPath>) -> Unit,
    private val config: NoteConfigStore,
    private val lockManager: VaultLockManager = VaultLockManager(),
    private val templateExpander: TemplateExpander = TemplateExpander(),
    private val clock: Clock = Clock.systemDefaultZone(),
    private val onVaultMutated: (vaultId: String) -> Unit = {},
) {
    constructor(
        vaultRegistry: VaultRegistryStore,
        storage: VaultStorage,
        indexer: VaultIndexer,
        config: NoteConfigStore,
        lockManager: VaultLockManager = VaultLockManager(),
        templateExpander: TemplateExpander = TemplateExpander(),
        clock: Clock = Clock.systemDefaultZone(),
        onVaultMutated: (vaultId: String) -> Unit = {},
    ) : this(
        vaultRegistry = vaultRegistry,
        storage = storage,
        indexSingleFile = { id, root, path, content ->
            indexer.indexSingleFile(id, root, path, knownContent = content)
        },
        reindexPaths = { id, root, paths ->
            indexer.reindexPaths(id, root, paths)
        },
        config = config,
        lockManager = lockManager,
        templateExpander = templateExpander,
        clock = clock,
        onVaultMutated = onVaultMutated,
    )

    suspend fun readNote(vaultId: String, path: VaultPath): String =
        lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            storage.readText(vault.rootDir, path)
        }

    suspend fun readNoteOrNull(vaultId: String, path: VaultPath): String? =
        lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            storage.readTextOrNull(vault.rootDir, path)
        }

    suspend fun saveNote(
        vaultId: String,
        path: VaultPath,
        content: String,
    ): VaultFileEntry {
        val entry = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            saveNoteLocked(vaultId, vault, path, content)
        }
        onVaultMutated(vaultId)
        return entry
    }

    suspend fun saveNoteGuarded(
        vaultId: String,
        path: VaultPath,
        content: String,
        expectedBaseContent: String?,
    ): SaveNoteResult {
        val result = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            if (expectedBaseContent != null) {
                val diskContent = storage.readTextOrNull(vault.rootDir, path)
                    ?: return@withWorkTreeLock SaveNoteResult.DeletedExternally
                if (diskContent != expectedBaseContent) {
                    return@withWorkTreeLock SaveNoteResult.Conflict(diskContent)
                }
            }
            val mutationKind = if (expectedBaseContent != null) {
                VaultMutationKind.CONTENT
            } else {
                VaultMutationKind.STRUCTURE
            }
            SaveNoteResult.Saved(
                saveNoteLocked(vaultId, vault, path, content, mutationKind = mutationKind),
            )
        }
        if (result is SaveNoteResult.Saved) {
            onVaultMutated(vaultId)
        }
        return result
    }

    suspend fun saveConflictCopy(
        vaultId: String,
        originalPath: VaultPath,
        content: String,
    ): VaultPath {
        val stamp = CONFLICT_TIME_FORMAT.format(ZonedDateTime.now(clock))
        val baseName = "${originalPath.nameWithoutExtension} (conflict $stamp)"
        val copyPath = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            val path = allocateUniqueMarkdownPath(vault.rootDir, originalPath.parent, baseName)
            saveNoteLocked(vaultId, vault, path, content)
            path
        }
        onVaultMutated(vaultId)
        return copyPath
    }

    suspend fun createNote(
        vaultId: String,
        title: String,
        folder: VaultPath? = null,
        templatePath: VaultPath? = null,
        initialContent: String? = null,
    ): VaultPath {
        val createdPath = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            val targetFolder = folder ?: resolveDefaultNewNoteFolder(vault.rootDir)
            val safeBaseName = sanitizeFileName(title)
            val path = allocateUniqueMarkdownPath(vault.rootDir, targetFolder, safeBaseName)

            val content = when {
                initialContent != null -> initialContent
                templatePath != null -> {
                    val rawTemplate = storage.readTextOrNull(vault.rootDir, templatePath).orEmpty()
                    val templatesCfg = config.readTemplatesConfig(vault.rootDir)
                    templateExpander.expand(
                        template = rawTemplate,
                        title = path.nameWithoutExtension,
                        defaultDateFormat = templatesCfg.dateFormat,
                        defaultTimeFormat = templatesCfg.timeFormat,
                        now = ZonedDateTime.now(clock),
                    )
                }
                else -> ""
            }

            saveNoteLocked(vaultId, vault, path, content)
            path
        }
        onVaultMutated(vaultId)
        return createdPath
    }

    suspend fun toggleTask(
        vaultId: String,
        path: VaultPath,
        lineNumber: Int,
        targetStatus: Char? = null,
    ): TaskMutationResult {
        val result = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            val current = storage.readText(vault.rootDir, path)
            val mutation = TaskLineMutator.toggleTask(current, lineNumber, targetStatus)
            if (mutation is TaskMutationResult.Updated) {
                saveNoteLocked(
                    vaultId = vaultId,
                    vault = vault,
                    path = path,
                    content = mutation.content,
                    mutationKind = VaultMutationKind.CONTENT,
                )
            }
            mutation
        }
        if (result is TaskMutationResult.Updated) {
            onVaultMutated(vaultId)
        }
        return result
    }

    suspend fun renameNote(
        vaultId: String,
        from: VaultPath,
        to: VaultPath,
    ) {
        if (from == to) return
        lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            storage.rename(vault.rootDir, from, to)
            updateBookmarksBestEffortLocked(vaultId, vault.rootDir) { bookmarks ->
                if (from.value in bookmarks) (bookmarks - from.value) + to.value else bookmarks
            }
            lockManager.markMutated(vaultId)
            reindexPaths(vaultId, vault.rootDir, listOf(from, to))
        }
        onVaultMutated(vaultId)
    }

    suspend fun renameNoteByTitle(
        vaultId: String,
        from: VaultPath,
        newTitle: String,
    ): VaultPath {
        val target = resolveRenameTarget(from.folderPath, newTitle)
            ?: throw IllegalArgumentException("Invalid note name")
        if (target == from) return from
        renameNote(vaultId, from, target)
        return target
    }

    suspend fun archiveNote(
        vaultId: String,
        path: VaultPath,
    ): VaultPath {
        if (isArchivedPath(path.value)) return path
        val archivedPath = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            val archiveParent = path.parent
                ?.let { VaultPath.of("$ARCHIVE_FOLDER/${it.value}") }
                ?: VaultPath.of(ARCHIVE_FOLDER)
            val target = allocateUniqueMarkdownPath(vault.rootDir, archiveParent, path.nameWithoutExtension)
            storage.rename(vault.rootDir, path, target)
            updateBookmarksBestEffortLocked(vaultId, vault.rootDir) { it - path.value }
            lockManager.markMutated(vaultId)
            reindexPaths(vaultId, vault.rootDir, listOf(path, target))
            target
        }
        onVaultMutated(vaultId)
        return archivedPath
    }

    suspend fun restoreNote(
        vaultId: String,
        path: VaultPath,
    ): VaultPath {
        if (!isArchivedPath(path.value)) return path
        val restoredPath = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            val stripped = path.value.removePrefix("$ARCHIVE_FOLDER/")
            val original = VaultPath.ofOrNull(stripped) ?: VaultPath.of(path.name)
            val target = allocateUniqueMarkdownPath(vault.rootDir, original.parent, original.nameWithoutExtension)
            storage.rename(vault.rootDir, path, target)
            storage.pruneEmptyDirectories(vault.rootDir, path.parent, VaultPath.of(ARCHIVE_FOLDER))
            lockManager.markMutated(vaultId)
            reindexPaths(vaultId, vault.rootDir, listOf(path, target))
            target
        }
        onVaultMutated(vaultId)
        return restoredPath
    }

    suspend fun toggleFavorite(
        vaultId: String,
        path: VaultPath,
    ): Boolean {
        val vault = requireVault(vaultId)
        var isNowFavorite = false
        config.updateBookmarkedPaths(vaultId, vault.rootDir) { current ->
            if (path.value in current) {
                isNowFavorite = false
                current - path.value
            } else {
                isNowFavorite = true
                current + path.value
            }
        }
        return isNowFavorite
    }

    suspend fun createFolder(
        vaultId: String,
        name: String,
        parentFolder: VaultPath? = null,
    ): VaultPath {
        val safeName = validateFolderName(name)
            ?: throw IllegalArgumentException("Invalid folder name")
        val folderPath = parentFolder?.resolve(safeName) ?: VaultPath.of(safeName)
        lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            storage.createFolder(vault.rootDir, folderPath)
            lockManager.markMutated(vaultId, VaultMutationKind.STRUCTURE)
        }
        return folderPath
    }

    suspend fun deleteNote(
        vaultId: String,
        path: VaultPath,
    ): Boolean {
        val deleted = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            val removed = storage.delete(vault.rootDir, path)
            if (removed) {
                updateBookmarksBestEffortLocked(vaultId, vault.rootDir) { it - path.value }
                if (isArchivedPath(path.value)) {
                    storage.pruneEmptyDirectories(vault.rootDir, path.parent, VaultPath.of(ARCHIVE_FOLDER))
                }
                lockManager.markMutated(vaultId)
            }
            reindexPaths(vaultId, vault.rootDir, listOf(path))
            removed
        }
        if (deleted) {
            onVaultMutated(vaultId)
        }
        return deleted
    }

    suspend fun openOrCreateDailyNote(
        vaultId: String,
        date: LocalDate = LocalDate.now(clock),
    ): DailyNoteResult {
        val result = lockManager.withWorkTreeLock(vaultId) {
            val vault = requireVault(vaultId)
            val dailyConfig = config.readDailyNotesConfig(vault.rootDir)
            val templatesConfig = config.readTemplatesConfig(vault.rootDir)
            val moment = ZonedDateTime.of(date, LocalTime.now(clock), clock.zone)

            val formattedName = templateExpander.formatDate(
                dateTime = moment,
                momentPattern = dailyConfig.format,
            )
            val dailyPath = buildDailyNotePath(
                folder = dailyConfig.folder,
                formattedName = formattedName,
                fallbackDate = date,
            )

            if (storage.exists(vault.rootDir, dailyPath)) {
                return@withWorkTreeLock DailyNoteResult(path = dailyPath, created = false)
            }
            val rawTemplate = loadDailyTemplate(vault.rootDir, dailyConfig.template, templatesConfig)
            val expanded = if (rawTemplate.isEmpty()) {
                "# ${dailyPath.nameWithoutExtension}\n\n"
            } else {
                templateExpander.expand(
                    template = rawTemplate,
                    title = dailyPath.nameWithoutExtension,
                    defaultDateFormat = templatesConfig.dateFormat,
                    defaultTimeFormat = templatesConfig.timeFormat,
                    now = moment,
                )
            }
            saveNoteLocked(vaultId, vault, dailyPath, expanded)
            DailyNoteResult(path = dailyPath, created = true)
        }
        if (result.created) {
            onVaultMutated(vaultId)
        }
        return result
    }

    private suspend fun updateBookmarksBestEffortLocked(
        vaultId: String,
        vaultRoot: File,
        transform: (Set<String>) -> Set<String>,
    ) {
        try {
            config.updateBookmarkedPathsLocked(vaultId, vaultRoot, transform)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            //
        }
    }

    private suspend fun saveNoteLocked(
        vaultId: String,
        vault: VaultConfig,
        path: VaultPath,
        content: String,
        mutationKind: VaultMutationKind = VaultMutationKind.STRUCTURE,
    ): VaultFileEntry {
        val entry = storage.writeText(vault.rootDir, path, content)
        lockManager.markMutated(vaultId, mutationKind)
        indexSingleFile(vaultId, vault.rootDir, path, content)
        return entry
    }

    private suspend fun resolveDefaultNewNoteFolder(vaultRoot: File): VaultPath? {
        val appConfig = config.readAppConfig(vaultRoot)
        if (appConfig.newFileLocation != NewFileLocation.FOLDER) return null
        return VaultPath.ofOrNull(appConfig.newFileFolderPath)
    }

    private suspend fun allocateUniqueMarkdownPath(
        vaultRoot: File,
        folder: VaultPath?,
        baseName: String,
    ): VaultPath {
        fun candidate(name: String): VaultPath =
            folder?.resolve("$name.md") ?: VaultPath.of("$name.md")

        val initial = candidate(baseName)
        if (!storage.exists(vaultRoot, initial)) return initial

        var suffix = 1
        while (true) {
            val next = candidate("$baseName $suffix")
            if (!storage.exists(vaultRoot, next)) return next
            suffix++
        }
    }

    private suspend fun loadDailyTemplate(
        vaultRoot: File,
        templateRef: String,
        templatesConfig: TemplatesConfig,
    ): String {
        val trimmed = templateRef.trim()
        if (trimmed.isEmpty()) return ""

        val candidates = buildList {
            VaultPath.ofOrNull(trimmed)?.let(::add)
            if (!trimmed.endsWith(".md", ignoreCase = true)) {
                VaultPath.ofOrNull("$trimmed.md")?.let(::add)
            }
            val folder = templatesConfig.folder.trim().trim('/')
            if (folder.isNotEmpty() && !trimmed.startsWith("$folder/")) {
                VaultPath.ofOrNull("$folder/$trimmed")?.let(::add)
                if (!trimmed.endsWith(".md", ignoreCase = true)) {
                    VaultPath.ofOrNull("$folder/$trimmed.md")?.let(::add)
                }
            }
        }
        for (candidate in candidates) {
            val text = storage.readTextOrNull(vaultRoot, candidate)
            if (text != null) return text
        }
        return ""
    }

    private fun buildDailyNotePath(
        folder: String,
        formattedName: String?,
        fallbackDate: LocalDate,
    ): VaultPath {
        val folderSegments = sanitizePathSegments(folder)
        val trimmedName = formattedName?.trim()?.let {
            if (it.endsWith(".md", ignoreCase = true)) it.dropLast(3) else it
        }
        val nameSegments = trimmedName
            ?.let(::sanitizePathSegments)
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(fallbackDate.toString())

        val candidate = (folderSegments + nameSegments).joinToString("/") + ".md"
        return VaultPath.ofOrNull(candidate) ?: VaultPath.of("$fallbackDate.md")
    }

    private fun sanitizePathSegments(raw: String): List<String> =
        raw.replace('\\', '/')
            .split('/')
            .mapNotNull { segment ->
                val trimmed = segment.trim()
                if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") {
                    null
                } else {
                    sanitizeSegment(trimmed).takeIf { it.isNotEmpty() }
                }
            }

    private fun sanitizeFileName(rawTitle: String): String {
        val trimmed = rawTitle.trim()
        val withoutExt = if (trimmed.endsWith(".md", ignoreCase = true)) trimmed.dropLast(3) else trimmed
        return sanitizeSegment(withoutExt).ifEmpty { "Untitled" }
    }

    private fun sanitizeSegment(raw: String): String = raw
        .replace(ILLEGAL_FILENAME_CHARS, " ")
        .replace(MULTI_SPACE, " ")
        .trim('.', ' ')

    private suspend fun requireVault(vaultId: String): VaultConfig =
        vaultRegistry.getVault(vaultId)
            ?: throw IllegalStateException("Vault '$vaultId' is not registered")

    companion object {
        const val ARCHIVE_FOLDER = "Archive"

        fun isArchivedPath(path: String): Boolean =
            path == ARCHIVE_FOLDER || path.startsWith("$ARCHIVE_FOLDER/")

        fun resolveRenameTarget(folderPath: String, rawNewName: String): VaultPath? {
            val trimmed = rawNewName.trim()
            val withoutExt = if (trimmed.endsWith(".md", ignoreCase = true)) trimmed.dropLast(3) else trimmed
            val cleaned = validateEntryName(withoutExt) ?: return null
            val rawPath = if (folderPath.isEmpty()) "$cleaned.md" else "$folderPath/$cleaned.md"
            val candidate = VaultPath.ofOrNull(rawPath) ?: return null
            return candidate.takeUnless { it.isHidden }
        }

        fun validateFolderName(rawName: String): String? = validateEntryName(rawName)

        private fun validateEntryName(raw: String): String? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty() || cleaned.startsWith('.') || ILLEGAL_FILENAME_CHARS.containsMatchIn(cleaned)) {
                return null
            }
            return cleaned
        }

        private val ILLEGAL_FILENAME_CHARS = Regex("""[/\\:*?"<>|\r\n\t]""")
        private val MULTI_SPACE = Regex("""\s+""")
        private val CONFLICT_TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm", Locale.US)
    }
}
