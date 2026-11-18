package dev.q2i.core

/** APP_DATA listings through the shell: one `find … -exec stat` round trip per folder. */
object FileListing {
    private val line = Regex("""^(regular file|regular empty file|directory|symbolic link)\|(\d+)\|(\d+)\|(.+)$""")
    private val duLine = Regex("""^(\d+)\s""")

    fun listCommand(dir: String): String =
        "find ${FilePaths.sh(dir)} -mindepth 1 -maxdepth 1 -exec stat -c '%F|%s|%Y|%n' {} +"

    /**
     * Lines `<type>|<bytes>|<mtime>|<path>`. A line is kept only when its path is exactly "<dir>/<valid name>", so
     * error lines ("stat: …: Permission denied") and names containing newlines (split across lines) are dropped.
     * Directory sizes are reported as 0 (the stat value is the inode size, not the content). The path is the last
     * field, so a name containing '|' still parses.
     */
    fun parse(dir: String, stdout: String): List<FileEntry> = stdout.lineSequence().mapNotNull { l ->
        val m = line.find(l.trimEnd('\r')) ?: return@mapNotNull null
        val path = m.groupValues[4]
        if (!path.startsWith("$dir/") || !FilePaths.isValidName(path.removePrefix("$dir/"))) return@mapNotNull null
        val type = m.groupValues[1]
        val isDir = type == "directory"
        FileEntry(
            path = path,
            isDir = isDir,
            bytes = if (isDir) 0 else m.groupValues[2].toLongOrNull() ?: return@mapNotNull null,
            modifiedEpochS = m.groupValues[3].toLongOrNull() ?: return@mapNotNull null,
            isLink = type == "symbolic link",
        )
    }.toList()

    /** `du -sk <path>` → bytes, or null. */
    fun duCommand(path: String): String = "du -sk ${FilePaths.sh(path)}"

    fun parseDu(stdout: String): Long? =
        stdout.lineSequence().firstNotNullOfOrNull { duLine.find(it)?.groupValues?.get(1)?.toLongOrNull() }?.times(1024)
}
