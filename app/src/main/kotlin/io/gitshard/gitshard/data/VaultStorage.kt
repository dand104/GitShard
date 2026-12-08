package io.gitshard.gitshard.data

import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.AtomicFileWriter
import io.gitshard.gitshard.core.VaultPath
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

data class VaultFileEntry(
    val path: VaultPath,
    val lastModified: Long,
    val fileSize: Long,
)

data class VaultScanResult(
    val markdownFiles: List<VaultFileEntry>,
    val allPaths: List<VaultPath>,
)

data class VaultDirectEntries(
    val folderPaths: List<String> = emptyList(),
    val attachmentFiles: List<VaultFileEntry> = emptyList(),
)

class VaultStorage(
    private val dispatchers: AppDispatchers = AppDispatchers(),
) {
    suspend fun scanVault(vaultRoot: File): VaultScanResult = withContext(dispatchers.io) {
        if (!vaultRoot.exists() || !vaultRoot.isDirectory) {
            return@withContext VaultScanResult(emptyList(), emptyList())
        }
        val rootPath = vaultRoot.canonicalFile.toPath()
        val markdownFiles = ArrayList<VaultFileEntry>()
        val allPaths = ArrayList<VaultPath>()

        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir == rootPath) return FileVisitResult.CONTINUE
                    val name = dir.fileName?.toString().orEmpty()
                    if (name.startsWith('.')) return FileVisitResult.SKIP_SUBTREE
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                    val name = file.fileName?.toString().orEmpty()
                    if (name.startsWith('.')) return FileVisitResult.CONTINUE

                    val relative = rootPath.relativize(file).toString()
                    val vaultPath = VaultPath.ofOrNull(relative) ?: return FileVisitResult.CONTINUE
                    allPaths.add(vaultPath)
                    if (vaultPath.isMarkdown) {
                        markdownFiles.add(
                            VaultFileEntry(
                                path = vaultPath,
                                lastModified = attrs.lastModifiedTime().toMillis(),
                                fileSize = attrs.size(),
                            ),
                        )
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            },
        )

        VaultScanResult(markdownFiles = markdownFiles, allPaths = allPaths)
    }

    suspend fun listDirectEntries(
        vaultRoot: File,
        folderPath: String,
    ): VaultDirectEntries = withContext(dispatchers.io) {
        val targetDir = if (folderPath.isEmpty()) {
            vaultRoot.canonicalFile
        } else {
            val rel = VaultPath.ofOrNull(folderPath) ?: return@withContext VaultDirectEntries()
            rel.resolveIn(vaultRoot)
        }
        if (!targetDir.exists() || !targetDir.isDirectory) {
            return@withContext VaultDirectEntries()
        }

        val rootPath = vaultRoot.canonicalFile.toPath()
        val dirPath = targetDir.toPath()
        val folders = ArrayList<String>()
        val attachments = ArrayList<VaultFileEntry>()

        try {
            Files.list(dirPath).use { stream ->
                val iterator = stream.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    val name = entry.fileName?.toString().orEmpty()
                    if (name.isEmpty() || name.startsWith('.')) continue

                    val attrs = try {
                        Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    } catch (_: IOException) {
                        continue
                    }

                    val relative = rootPath.relativize(entry).toString()
                    val vaultPath = VaultPath.ofOrNull(relative) ?: continue
                    when {
                        attrs.isDirectory -> folders.add(vaultPath.value)
                        attrs.isRegularFile && !vaultPath.isMarkdown -> {
                            attachments.add(
                                VaultFileEntry(
                                    path = vaultPath,
                                    lastModified = attrs.lastModifiedTime().toMillis(),
                                    fileSize = attrs.size(),
                                ),
                            )
                        }
                    }
                }
            }
        } catch (_: IOException) {
            return@withContext VaultDirectEntries()
        }

        folders.sortBy { it.lowercase() }
        attachments.sortBy { it.path.name.lowercase() }
        VaultDirectEntries(folderPaths = folders, attachmentFiles = attachments)
    }

    suspend fun stat(vaultRoot: File, path: VaultPath): VaultFileEntry? = withContext(dispatchers.io) {
        val file = path.resolveIn(vaultRoot)
        if (!file.exists() || !file.isFile) return@withContext null
        VaultFileEntry(
            path = path,
            lastModified = file.lastModified(),
            fileSize = file.length(),
        )
    }

    suspend fun exists(vaultRoot: File, path: VaultPath): Boolean = withContext(dispatchers.io) {
        val file = path.resolveIn(vaultRoot)
        file.exists() && file.isFile
    }

    suspend fun readText(vaultRoot: File, path: VaultPath): String = withContext(dispatchers.io) {
        path.resolveIn(vaultRoot).readText(Charsets.UTF_8)
    }

    suspend fun readTextOrNull(vaultRoot: File, path: VaultPath): String? = withContext(dispatchers.io) {
        val file = path.resolveIn(vaultRoot)
        if (!file.exists() || !file.isFile) null else file.readText(Charsets.UTF_8)
    }

    suspend fun writeText(
        vaultRoot: File,
        path: VaultPath,
        content: String,
    ): VaultFileEntry = withContext(dispatchers.io) {
        val target = path.resolveIn(vaultRoot)
        AtomicFileWriter.writeText(target, content)
        VaultFileEntry(
            path = path,
            lastModified = target.lastModified(),
            fileSize = target.length(),
        )
    }

    suspend fun rename(
        vaultRoot: File,
        from: VaultPath,
        to: VaultPath,
    ): VaultFileEntry = withContext(dispatchers.io) {
        val source = from.resolveIn(vaultRoot)
        require(source.exists() && source.isFile) { "Source file does not exist: ${from.value}" }
        if (from == to) {
            return@withContext VaultFileEntry(to, source.lastModified(), source.length())
        }
        val sourcePath = source.toPath()
        val targetCanonical = to.resolveIn(vaultRoot)
        val targetParent = requireNotNull(targetCanonical.parentFile) {
            "Target path has no parent directory: ${to.value}"
        }
        val targetPath = targetParent.toPath().resolve(to.name)
        val targetExists = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
        val samePhysicalFile = targetExists &&
            Files.exists(targetPath) &&
            Files.isSameFile(sourcePath, targetPath)
        require(!targetExists || samePhysicalFile) {
            "Target file already exists: ${to.value}"
        }
        Files.createDirectories(targetParent.toPath())

        val atomicOptions = if (samePhysicalFile) {
            arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } else {
            arrayOf(StandardCopyOption.ATOMIC_MOVE)
        }
        try {
            Files.move(sourcePath, targetPath, *atomicOptions)
        } catch (_: AtomicMoveNotSupportedException) {
            if (samePhysicalFile) {
                Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(sourcePath, targetPath)
            }
        }
        val moved = targetPath.toFile()
        VaultFileEntry(
            path = to,
            lastModified = moved.lastModified(),
            fileSize = moved.length(),
        )
    }

    suspend fun delete(vaultRoot: File, path: VaultPath): Boolean = withContext(dispatchers.io) {
        Files.deleteIfExists(path.resolveIn(vaultRoot).toPath())
    }

    suspend fun pruneEmptyDirectories(
        vaultRoot: File,
        startFolder: VaultPath?,
        boundaryFolder: VaultPath,
    ) = withContext(dispatchers.io) {
        var current = startFolder ?: return@withContext
        val boundaryPrefix = "${boundaryFolder.value}/"
        while (current == boundaryFolder || current.value.startsWith(boundaryPrefix)) {
            val dir = current.resolveIn(vaultRoot).toPath()
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) break
            val isEmpty = try {
                Files.list(dir).use { !it.findFirst().isPresent }
            } catch (_: IOException) {
                false
            }
            if (!isEmpty) break
            runCatching { Files.deleteIfExists(dir) }
            if (current == boundaryFolder) break
            current = current.parent ?: break
        }
    }

    suspend fun createFolder(vaultRoot: File, folderPath: VaultPath) = withContext(dispatchers.io) {
        Files.createDirectories(folderPath.resolveIn(vaultRoot).toPath())
        Unit
    }
}
