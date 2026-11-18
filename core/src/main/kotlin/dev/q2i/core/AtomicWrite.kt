package dev.q2i.core

import kotlinx.serialization.KSerializer
import java.io.File
import java.io.FileOutputStream

/**
 * Writes [text] to [file] through a temp file in [dir] and a rename, so a crash never leaves half a file
 * behind. The temp file is flushed to disk (fsync) before the rename, so a power loss right after the rename
 * can't leave an empty file in its place.
 */
internal fun writeAtomically(dir: File, file: File, text: String) {
    dir.mkdirs()
    val tmp = File(dir, file.name + ".tmp")
    FileOutputStream(tmp).use { out ->
        out.write(text.toByteArray(Charsets.UTF_8))
        out.flush()
        out.fd.sync()
    }
    if (!tmp.renameTo(file)) {
        file.delete()
        check(tmp.renameTo(file)) { "Could not write $file" }
    }
}

/** A state file that exists but can't be read, and has no good backup either. Q2I won't overwrite it. */
class StateFileDamaged(val file: File) : IllegalStateException(
    "${file.name} is damaged and could not be read; Q2I kept it as it is and changed nothing",
)

/** The copy of [file] kept as the last good version (written after every successful write). */
internal fun backupOf(file: File): File = File(file.parentFile, file.name + ".bak")

internal sealed interface Stored<out T> {
    data object Missing : Stored<Nothing>
    data class Good<T>(val value: T, val fromBackup: Boolean) : Stored<T>
    data object Damaged : Stored<Nothing>
}

internal fun <T> parseFile(file: File, s: KSerializer<T>): T? =
    if (!file.isFile) null else runCatching { Json.decodeFromString(s, file.readText()) }.getOrNull()

/**
 * Reads [file]; when it exists but can't be parsed (empty, cut off, edited by hand), falls back to its
 * `.bak` copy. [Stored.Damaged] when neither can be read.
 */
internal fun <T> readStored(file: File, s: KSerializer<T>): Stored<T> {
    if (!file.isFile) return Stored.Missing
    parseFile(file, s)?.let { return Stored.Good(it, false) }
    parseFile(backupOf(file), s)?.let { return Stored.Good(it, true) }
    return Stored.Damaged
}

/**
 * Writes [text] to [file] and then to its `.bak` copy. Refuses (throws [StateFileDamaged]) when [file]
 * exists, can't be parsed with [s] and has no readable backup: its contents would otherwise be lost.
 */
internal fun <T> writeStored(dir: File, file: File, text: String, s: KSerializer<T>) {
    if (readStored(file, s) == Stored.Damaged) throw StateFileDamaged(file)
    writeAtomically(dir, file, text)
    writeAtomically(dir, backupOf(file), text)
}
