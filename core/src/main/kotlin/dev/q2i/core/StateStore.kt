package dev.q2i.core

import java.io.File

/**
 * snapshot.json, applied.json, overrides.json, profiles.json and log.jsonl in one directory (on the headset:
 * /sdcard/Android/data/dev.q2i/files/state/). Writes go through a temp file so a crash never
 * leaves half a file behind.
 */
class StateStore(val dir: File) {
    private val snapshotFile = File(dir, "snapshot.json")
    private val appliedFile = File(dir, "applied.json")
    private val overridesFile = File(dir, "overrides.json")
    private val profilesFile = File(dir, "profiles.json")
    val log = ActionLog(File(dir, "log.jsonl"))

    fun readSnapshot(): Snapshot? = read(snapshotFile)?.let { Json.decodeFromString(Snapshot.serializer(), it) }

    fun writeSnapshot(snapshot: Snapshot) = write(snapshotFile, Json.encodeToString(Snapshot.serializer(), snapshot))

    fun readApplied(): Applied = read(appliedFile)?.let { Json.decodeFromString(Applied.serializer(), it) } ?: Applied()

    fun writeApplied(applied: Applied) = write(appliedFile, Json.encodeToString(Applied.serializer(), applied))

    @Synchronized
    fun updateApplied(change: (Applied) -> Applied): Applied = change(readApplied()).also(::writeApplied)

    /** The user's per-package overrides. Unreadable files count as none (everything follows the profile). */
    fun readOverrides(): Map<String, Override> = read(overridesFile)
        ?.let { runCatching { Json.decodeFromString(OverridesFile.serializer(), it).overrides }.getOrNull() }
        .orEmpty()
        .filterValues { it != Override.FOLLOW_PROFILE }

    fun writeOverrides(overrides: Map<String, Override>) = write(
        overridesFile,
        Json.encodeToString(OverridesFile.serializer(), OverridesFile(overrides = overrides.filterValues { it != Override.FOLLOW_PROFILE }.toSortedMap())),
    )

    @Synchronized
    fun updateOverrides(change: (Map<String, Override>) -> Map<String, Override>): Map<String, Override> =
        change(readOverrides()).also(::writeOverrides)

    fun readProfiles(): List<CustomProfile> = read(profilesFile)
        ?.let { runCatching { Json.decodeFromString(ProfilesFile.serializer(), it).profiles }.getOrNull() }
        .orEmpty()

    fun writeProfiles(profiles: List<CustomProfile>) =
        write(profilesFile, Json.encodeToString(ProfilesFile.serializer(), ProfilesFile(profiles = profiles)))

    @Synchronized
    fun updateProfiles(change: (List<CustomProfile>) -> List<CustomProfile>): List<CustomProfile> =
        change(readProfiles()).also(::writeProfiles)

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
