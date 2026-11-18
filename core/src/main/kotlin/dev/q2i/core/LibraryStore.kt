package dev.q2i.core

import java.io.File

/**
 * library.json in [dir], with the same rules as [HealthStore]: atomic writes, and an unreadable file is kept as
 * `library.json.bad` while defaults are used. Not mirrored for the PC scripts (preferences only, nothing to restore).
 */
class LibraryStore(val dir: File) {
    private val file = File(dir, "library.json")

    @Synchronized
    fun read(): LibraryFile {
        if (!file.isFile) return LibraryFile()
        val parsed = runCatching { Json.decodeFromString(LibraryFile.serializer(), file.readText()) }
        parsed.getOrNull()?.let { return it }
        val bad = File(dir, file.name + ".bad")
        bad.delete()
        if (!file.renameTo(bad)) {
            file.copyTo(bad, overwrite = true)
            file.delete()
        }
        return LibraryFile()
    }

    /** Read-modify-write under the lock; returns the new value. Never call from the main thread. */
    @Synchronized
    fun update(change: (LibraryFile) -> LibraryFile): LibraryFile =
        change(read()).also { writeAtomically(dir, file, Json.encodeToString(LibraryFile.serializer(), it)) }
}

/**
 * library-cache.json in [dir]: a disposable cache, so anything wrong with it (missing, unreadable, another schema or
 * key) just means "empty" and an unreadable file is deleted. Writes are atomic.
 */
class LibraryCacheStore(val dir: File) {
    private val file = File(dir, "library-cache.json")

    /** The cached entries when the file matches [key] and the current schema, else empty. */
    @Synchronized
    fun read(key: String): Map<String, LibraryCacheEntry> {
        if (!file.isFile) return emptyMap()
        val parsed = runCatching { Json.decodeFromString(LibraryCacheFile.serializer(), file.readText()) }.getOrNull()
        if (parsed == null) {
            file.delete()
            return emptyMap()
        }
        return if (parsed.schema == LibraryCacheFile.SCHEMA && parsed.key == key) parsed.apps else emptyMap()
    }

    /** Never call from the main thread. */
    @Synchronized
    fun write(key: String, apps: Map<String, LibraryCacheEntry>) =
        writeAtomically(dir, file, Json.encodeToString(LibraryCacheFile.serializer(), LibraryCacheFile(key = key, apps = apps)))
}
