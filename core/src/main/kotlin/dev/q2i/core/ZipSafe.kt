package dev.q2i.core

class UnsafeZipEntry(name: String) : Exception("Unsafe entry: $name")

/** Where a zip entry may be written: never outside the target folder (zip slip), never an absolute or drive path. */
object ZipSafe {
    const val MAX_ENTRIES = 10_000

    /** Space kept free after extracting. */
    const val RESERVE_BYTES = 500_000_000L

    private val drive = Regex("""^[A-Za-z]:""")

    /**
     * Backslashes are separators, "." and empty segments dropped, "a/../b" → "b". Absolute names, drive letters,
     * NUL and ".." that would leave the target throw.
     */
    fun segments(entryName: String): List<String> {
        if ('\u0000' in entryName) throw UnsafeZipEntry(entryName)
        val n = entryName.replace('\\', '/')
        if (n.startsWith("/") || drive.containsMatchIn(n)) throw UnsafeZipEntry(entryName)
        val out = ArrayDeque<String>()
        for (s in n.split('/')) {
            when (s) {
                "", "." -> Unit
                ".." -> if (out.isEmpty()) throw UnsafeZipEntry(entryName) else out.removeLast()
                else -> out.addLast(s)
            }
        }
        return out.toList()
    }

    /** "<targetDir>/<segments>"; throws when it would be the target itself or outside it, or a segment is not a valid name. */
    fun target(targetDir: String, entryName: String): String {
        val dir = FilePaths.checked(targetDir) ?: throw UnsafeZipEntry(entryName)
        val segs = segments(entryName)
        if (segs.isEmpty() || !segs.all(FilePaths::isValidName)) throw UnsafeZipEntry(entryName)
        val path = segs.fold(dir) { acc, s -> FilePaths.child(acc, s) }
        if (FilePaths.checked(path) == null || !path.startsWith("$dir/")) throw UnsafeZipEntry(entryName)
        return path
    }

    /**
     * Zip bombs: the uncompressed total (sum of entry sizes; unknown sizes count as [unknownAs]) must leave
     * [RESERVE_BYTES] free. The sum saturates, so huge declared sizes can't wrap around to a small number.
     *
     * The declared sizes come from the archive and can lie: an extractor must also count the bytes it actually
     * writes and stop once that total passes the allowance checked here (free space minus [RESERVE_BYTES]).
     */
    fun fits(entrySizes: List<Long>, freeBytes: Long, unknownAs: Long = 0): Boolean {
        if (entrySizes.size > MAX_ENTRIES) return false
        val allowance = freeBytes - RESERVE_BYTES
        if (allowance < 0) return false
        var total = 0L
        for (size in entrySizes) {
            val n = if (size < 0) unknownAs.coerceAtLeast(0) else size
            if (n > allowance - total) return false
            total += n
        }
        return true
    }
}
