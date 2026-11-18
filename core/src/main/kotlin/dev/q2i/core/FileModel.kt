package dev.q2i.core

enum class FileKind { FOLDER, IMAGE, VIDEO, AUDIO, APK, OBB, ARCHIVE, TEXT, SPLIT_APK, OTHER }

data class FileEntry(
    val path: String,
    val isDir: Boolean,
    /** Content size for files; 0 for folders (measured on demand). */
    val bytes: Long,
    val modifiedEpochS: Long,
    /** Symbolic links are listed but never followed or changed. */
    val isLink: Boolean = false,
) {
    val name: String get() = FilePaths.name(path)
    val kind: FileKind get() = FileNames.kind(name, isDir)
}

enum class FileSortField { NAME, DATE, SIZE }

data class FileSort(val field: FileSortField = FileSortField.NAME, val descending: Boolean = false)

/** Folders first, then [sort]; names compare case-insensitively, ties by path. */
fun sortEntries(entries: List<FileEntry>, sort: FileSort): List<FileEntry> {
    val byField: Comparator<FileEntry> = when (sort.field) {
        FileSortField.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        FileSortField.DATE -> compareBy { it.modifiedEpochS }
        FileSortField.SIZE -> compareBy { it.bytes }
    }
    val ordered = if (sort.descending) byField.reversed() else byField
    return entries.sortedWith(compareBy<FileEntry> { !it.isDir }.then(ordered).thenBy { it.path })
}

object FileNames {
    private val image = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic")
    private val video = setOf("mp4", "mkv", "webm", "mov", "avi", "m4v")
    // .egg = Unity Ogg audio used by Beat Saber songs.
    private val audio = setOf("mp3", "ogg", "wav", "flac", "m4a", "aac", "egg")
    // .qmod = Beat Saber mod package (a zip).
    private val archive = setOf("zip", "7z", "rar", "tar", "gz", "qmod")
    private val text = setOf("txt", "json", "log", "cfg", "ini", "xml", "csv", "md", "yaml", "yml", "properties", "lua")
    private val split = setOf("apks", "xapk", "apkm")

    /** Lower-case extension without the dot; "" for none and for dot-files (".nomedia"). */
    fun extension(name: String): String = if (name.lastIndexOf('.') > 0) name.substringAfterLast('.').lowercase() else ""

    fun kind(name: String, isDir: Boolean): FileKind = if (isDir) FileKind.FOLDER else when (extension(name)) {
        in image -> FileKind.IMAGE
        in video -> FileKind.VIDEO
        in audio -> FileKind.AUDIO
        "apk" -> FileKind.APK
        "obb" -> FileKind.OBB
        in archive -> FileKind.ARCHIVE
        in text -> FileKind.TEXT
        in split -> FileKind.SPLIT_APK
        else -> FileKind.OTHER
    }

    /**
     * "a.txt" → "a (1).txt" → "a (2).txt"; folders and dot-files get the suffix at the end. Case-insensitive
     * (Android's shared storage is).
     */
    fun unique(name: String, taken: Set<String>, isDir: Boolean = false): String {
        val lower = taken.mapTo(HashSet()) { it.lowercase() }
        if (name.lowercase() !in lower) return name
        val dot = if (isDir) -1 else name.lastIndexOf('.')
        val (base, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
        var n = 1
        while (true) {
            // A name already at the 255-byte limit loses characters from its end, before the suffix.
            var b = base
            while (b.length > 1 && !FilePaths.isValidName("$b ($n)$ext")) b = b.dropLast(1)
            val candidate = "$b ($n)$ext"
            if (candidate.lowercase() !in lower && FilePaths.isValidName(candidate)) return candidate
            n++
            require(n < 100_000) { "No free name for $name" }
        }
    }
}
