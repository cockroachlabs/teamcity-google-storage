

package jetbrains.buildServer.serverSide.artifacts.google

/**
 * Content types for build artifacts that browsers should display instead of download.
 *
 * Neither URLConnection.guessContentTypeFromName nor Files.probeContentType knows
 * `.log` and similar build output extensions, so those artifacts end up stored as
 * `application/octet-stream`. The agent uses this mapping when uploading and the
 * server uses it when signing download URLs, so objects uploaded before the mapping
 * existed are displayed correctly too.
 */
object GoogleContentTypes {
    const val TEXT_PLAIN_UTF8 = "text/plain; charset=utf-8"

    private val TEXT_EXTENSIONS = setOf(
        "cfg", "conf", "csv", "diff", "err", "go", "ini", "log", "md", "out", "patch",
        "properties", "sh", "sql", "stderr", "stdout", "toml", "tsv", "txt", "yaml", "yml"
    )

    /**
     * Returns the content type to use for a plain-text artifact, or null when
     * the file name doesn't have a known plain-text extension.
     */
    fun getTextContentType(fileName: String): String? {
        val name = fileName.substringAfterLast('/').substringAfterLast('\\')
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) {
            return null
        }
        val extension = name.substring(dot + 1).lowercase()
        return if (extension in TEXT_EXTENSIONS) TEXT_PLAIN_UTF8 else null
    }
}
