package io.gitshard.gitshard.git

import java.net.URI

object GitRemoteUrlValidator {
    fun validate(rawUrl: String): String? {
        val url = rawUrl.trim()
        if (url.isEmpty()) return "Enter a repository URL"
        if (url.startsWith("git@") || url.startsWith("ssh://", ignoreCase = true)) {
            return "SSH URLs are not supported yet. Use an HTTPS repository URL."
        }
        if (url.startsWith("http://", ignoreCase = true)) {
            return "Insecure HTTP URLs are not supported. Use an HTTPS repository URL."
        }
        if (url.startsWith("file://", ignoreCase = true)) {
            return "Local file URLs are not supported. Use an HTTPS repository URL."
        }
        if (!url.startsWith("https://", ignoreCase = true)) {
            return "Repository URL must start with https://"
        }
        val parsed = runCatching { URI(url) }.getOrNull()
            ?: return "Enter a valid repository URL"
        if (parsed.host.isNullOrBlank()) return "Enter a valid repository URL"
        return null
    }
}
