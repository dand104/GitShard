package io.gitshard.gitshard.git

internal object CommitMessageGenerator {

    private const val MAX_LISTED_FILES = 3

    fun generate(
        added: Collection<String>,
        modified: Collection<String>,
        deleted: Collection<String>,
        isMergeCompletion: Boolean = false,
    ): String {
        if (isMergeCompletion) {
            return "Merge remote changes"
        }

        val deletedSet = deleted.toSet()
        val addedSet = added.filterNotTo(LinkedHashSet()) { it in deletedSet }
        val modifiedSet = modified.filterNotTo(LinkedHashSet()) { it in deletedSet || it in addedSet }

        val allPaths = LinkedHashSet<String>(addedSet.size + modifiedSet.size + deletedSet.size).apply {
            addAll(addedSet)
            addAll(modifiedSet)
            addAll(deletedSet)
        }
        if (allPaths.isEmpty()) {
            return "Sync vault"
        }

        val verb = when {
            modifiedSet.isEmpty() && deletedSet.isEmpty() -> "Add"
            addedSet.isEmpty() && modifiedSet.isEmpty() -> "Delete"
            else -> "Update"
        }

        if (allPaths.size <= MAX_LISTED_FILES) {
            return "$verb ${formatDisplayNames(allPaths).joinToString(", ")}"
        }

        val noun = if (allPaths.all { it.endsWith(".md", ignoreCase = true) }) "notes" else "files"
        return "$verb ${allPaths.size} $noun"
    }

    private fun formatDisplayNames(paths: Collection<String>): List<String> {
        val normalized = paths.map { it.replace('\\', '/').trim('/') }
        val nameCounts = normalized.groupingBy { it.substringAfterLast('/') }.eachCount()
        return normalized.map { path ->
            val fileName = path.substringAfterLast('/')
            if ((nameCounts[fileName] ?: 0) > 1) path else fileName
        }.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
}
