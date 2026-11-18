package dev.q2i.core

import java.io.File

/**
 * snapshot.json, applied.json and log.jsonl in one directory (on the headset:
 * /sdcard/Android/data/dev.q2i/files/state/). Writes go through a temp file so a crash never
 * leaves half a file behind.
 */
class StateStore(val dir: File) {
    private val snapshotFile = File(dir, "snapshot.json")
    private val appliedFile = File(dir, "applied.json")
    val log = ActionLog(File(dir, "log.jsonl"))

    fun readSnapshot(): Snapshot? = read(snapshotFile)?.let { Json.decodeFromString(Snapshot.serializer(), it) }

    fun writeSnapshot(snapshot: Snapshot) = write(snapshotFile, Json.encodeToString(Snapshot.serializer(), snapshot))

    fun readApplied(): Applied = read(appliedFile)?.let { Json.decodeFromString(Applied.serializer(), it) } ?: Applied()

    fun writeApplied(applied: Applied) = write(appliedFile, Json.encodeToString(Applied.serializer(), applied))

    @Synchronized
    fun updateApplied(change: (Applied) -> Applied): Applied = change(readApplied()).also(::writeApplied)

    private fun read(file: File): String? = file.takeIf { it.isFile }?.readText()

    @Synchronized
    private fun write(file: File, text: String) {
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "Could not write $file" }
        }
    }
}

/** Append-only JSONL action log. */
class ActionLog(val file: File) {
    @Synchronized
    fun append(entry: LogEntry) {
        file.parentFile?.mkdirs()
        file.appendText(Json.encodeToString(LogEntry.serializer(), entry) + "\n")
    }

    /** All entries, oldest first. Lines that fail to parse are skipped. */
    @Synchronized
    fun readAll(): List<LogEntry> {
        if (!file.isFile) return emptyList()
        return file.readLines().filter { it.isNotBlank() }.mapNotNull {
            runCatching { Json.decodeFromString(LogEntry.serializer(), it) }.getOrNull()
        }
    }
}
