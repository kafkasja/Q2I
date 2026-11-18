package dev.q2i.core

import java.io.File
import java.io.RandomAccessFile

/**
 * snapshot.json, applied.json, overrides.json, profiles.json and log.jsonl in one directory.
 *
 * On the headset [dir] is app-private (`files/state/`) and is the only copy Q2I reads: these files
 * drive privileged actions, so nothing outside the app may change them. After every write the file
 * is copied to [mirrorDir] (`/sdcard/Android/data/dev.q2i/files/state/`), where the PC scripts
 * read it. The mirror is never read back. Writes go through a temp file so a crash never leaves
 * half a file behind.
 */
class StateStore(val dir: File, private val mirrorDir: File? = null) {
    private val snapshotFile = File(dir, SNAPSHOT)
    private val appliedFile = File(dir, APPLIED)
    private val overridesFile = File(dir, OVERRIDES)
    private val profilesFile = File(dir, PROFILES)
    val log = ActionLog(File(dir, LOG), mirrorDir?.let { File(it, LOG) }, onMirrorError = { lastMirrorError = it })

    /** Why the last copy to the PC-readable mirror failed, or null. The private copy is always written. */
    @Volatile
    var lastMirrorError: String? = null
        private set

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

    /**
     * One-time move from the old shared-storage location: copies the state files from [old] when
     * [dir] has none of them yet. Returns the names copied. Later calls do nothing.
     */
    @Synchronized
    fun migrateFrom(old: File): List<String> {
        val marker = File(dir, MIGRATED)
        if (marker.isFile) return emptyList()
        val copied = if (FILES.none { File(dir, it).isFile }) {
            FILES.filter { File(old, it).isFile }.onEach { File(old, it).copyTo(File(dir, it), overwrite = true) }
        } else {
            emptyList()
        }
        dir.mkdirs()
        marker.writeText("")
        if (copied.isNotEmpty()) mirrorAll()
        return copied
    }

    /** Copies every private state file to the mirror, e.g. after a migration or when the mirror was deleted. */
    fun mirrorAll() {
        val m = mirrorDir ?: return
        lastMirrorError = runCatching {
            FILES.forEach { name ->
                val f = File(dir, name)
                if (f.isFile) atomicWrite(m, File(m, name), f.readText())
            }
        }.exceptionOrNull()?.let { "Could not copy Q2I's state for PC scripts: ${it.message}" }
    }

    private fun read(file: File): String? = file.takeIf { it.isFile }?.readText()

    @Synchronized
    private fun write(file: File, text: String) {
        atomicWrite(dir, file, text)
        val m = mirrorDir ?: return
        lastMirrorError = runCatching { atomicWrite(m, File(m, file.name), text) }
            .exceptionOrNull()?.let { "Could not copy ${file.name} for PC scripts: ${it.message}" }
    }

    private fun atomicWrite(dir: File, file: File, text: String) {
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "Could not write $file" }
        }
    }

    companion object {
        const val SNAPSHOT = "snapshot.json"
        const val APPLIED = "applied.json"
        const val OVERRIDES = "overrides.json"
        const val PROFILES = "profiles.json"
        const val LOG = "log.jsonl"
        private const val MIGRATED = ".migrated"
        val FILES = listOf(SNAPSHOT, APPLIED, OVERRIDES, PROFILES, LOG)
    }
}

/**
 * JSONL action log. Each line is also appended to [mirror] when there is one.
 *
 * The log is capped: once it holds more than [maxLines] lines or [maxBytes] bytes, the newest
 * [keepLines] entries stay in [file] and the older ones move to `log.1.jsonl` (one generation,
 * replaced on the next rotation). Unparseable lines are dropped during rotation.
 */
class ActionLog(
    val file: File,
    private val mirror: File? = null,
    private val onMirrorError: (String?) -> Unit = {},
    private val maxLines: Int = MAX_LINES,
    private val keepLines: Int = KEEP_LINES,
    private val maxBytes: Long = MAX_BYTES,
) {
    /** The previous generation, written by rotation. */
    val previousFile = File(file.parentFile, file.name.removeSuffix(".jsonl") + ".1.jsonl")

    /** Lines in [file], counted once and then kept up to date; -1 until first needed. */
    private var lineCount = -1

    @Synchronized
    fun append(entry: LogEntry) {
        val line = Json.encodeToString(LogEntry.serializer(), entry) + "\n"
        file.parentFile?.mkdirs()
        file.appendText(line)
        mirrorAction { m ->
            m.parentFile?.mkdirs()
            m.appendText(line)
        }
        if (lineCount < 0) lineCount = countLines() else lineCount++
        if (lineCount > maxLines || file.length() > maxBytes) rotate()
    }

    /** All entries, oldest first. Lines that fail to parse are skipped. */
    @Synchronized
    fun readAll(): List<LogEntry> {
        if (!file.isFile) return emptyList()
        return file.readLines().mapNotNull(::parse)
    }

    /** The newest [n] entries, oldest first, read from the end of the file. */
    @Synchronized
    fun readRecent(n: Int): List<LogEntry> {
        if (n <= 0 || !file.isFile) return emptyList()
        val out = ArrayDeque<LogEntry>()
        RandomAccessFile(file, "r").use { raf ->
            var pos = raf.length()
            var carry = ByteArray(0)
            val chunk = 8192
            while (pos > 0 && out.size < n) {
                val size = minOf(chunk.toLong(), pos).toInt()
                pos -= size
                val buf = ByteArray(size)
                raf.seek(pos)
                raf.readFully(buf)
                val data = buf + carry
                // Every complete line after the first newline in this window; the part before it may be cut.
                var end = data.size
                var i = data.size - 1
                while (i >= 0 && out.size < n) {
                    if (data[i] == '\n'.code.toByte()) {
                        parse(String(data, i + 1, end - i - 1, Charsets.UTF_8))?.let { out.addFirst(it) }
                        end = i
                    }
                    i--
                }
                carry = data.copyOfRange(0, end)
            }
            if (pos == 0L && out.size < n && carry.isNotEmpty()) parse(String(carry, Charsets.UTF_8))?.let { out.addFirst(it) }
        }
        return out.toList()
    }

    private fun parse(line: String): LogEntry? =
        if (line.isBlank()) null else runCatching { Json.decodeFromString(LogEntry.serializer(), line) }.getOrNull()

    private fun countLines(): Int = if (!file.isFile) 0 else file.useLines { it.count { l -> l.isNotBlank() } }

    private fun rotate() {
        val entries = file.readLines().filter { parse(it) != null }
        val keep = entries.takeLast(keepLines)
        val old = entries.dropLast(keep.size)
        val keepText = keep.joinToString("") { it + "\n" }
        val oldText = old.joinToString("") { it + "\n" }
        replace(previousFile, oldText)
        replace(file, keepText)
        lineCount = keep.size
        mirrorAction { m ->
            replace(File(m.parentFile, previousFile.name), oldText)
            replace(m, keepText)
        }
    }

    private fun mirrorAction(block: (File) -> Unit) {
        val m = mirror ?: return
        runCatching { block(m) }.exceptionOrNull()?.let { onMirrorError("Could not copy the log for PC scripts: ${it.message}") }
    }

    /** Writes through a temp file so a crash never leaves half a log behind. */
    private fun replace(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "Could not write $target" }
        }
    }

    companion object {
        const val MAX_LINES = 2_000
        const val KEEP_LINES = 1_500
        const val MAX_BYTES = 1L shl 20
    }
}
