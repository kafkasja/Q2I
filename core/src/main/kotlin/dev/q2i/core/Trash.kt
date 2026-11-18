package dev.q2i.core

import kotlinx.serialization.Serializable
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

@Serializable
data class TrashEntry(
    /** The folder inside the trash that holds the item: `<TRASH_DIR>/<id>/<name>`. */
    val id: String,
    /** Where it came from; null for an item found in the trash without an entry (restored to Download). */
    val originalPath: String?,
    val name: String,
    val isDir: Boolean,
    val bytes: Long,
    /** ISO-8601 instant. */
    val deletedAt: String,
    /**
     * Written before the move starts, so a crash or a lost connection mid-move still knows where the item came
     * from. Kept while its folder is still empty (a slow move across storage areas) for [Trash.PENDING_KEEP].
     */
    val pending: Boolean = false,
) {
    val path: String get() = Trash.itemPath(id, name)
}

@Serializable
data class TrashIndex(val format: Int = 1, val items: List<TrashEntry> = emptyList())

object Trash {
    const val KEEP_DAYS = 7L
    const val INDEX_NAME = "index.json"

    /** A pending entry whose item never arrived is dropped after this long. */
    val PENDING_KEEP: Duration = Duration.ofDays(1)

    /**
     * Clocks before this are wrong (a headset that lost its time starts in the past): nothing is purged, and a
     * deletion date before it is not trusted.
     */
    val MIN_PLAUSIBLE: Instant = Instant.parse("2025-01-01T00:00:00Z")

    /** A deletion date this far after now means the clock was ahead then (or is behind now). */
    private val FUTURE_SLACK: Duration = Duration.ofDays(1)
    private val idPattern = Regex("""^\d{1,19}-[0-9a-f]{8}$""")

    fun newId(nowMs: Long, random: Long): String = "%d-%08x".format(nowMs, random and 0xffffffffL)

    fun isValidId(id: String) = idPattern.matches(id)

    fun itemDir(id: String): String {
        require(isValidId(id)) { "Invalid trash id: $id" }
        return "${FilePaths.TRASH_DIR}/$id"
    }

    fun itemPath(id: String, name: String): String = FilePaths.child(itemDir(id), name)

    private fun deletedAt(e: TrashEntry): Instant? = try {
        Instant.parse(e.deletedAt)
    } catch (_: DateTimeParseException) {
        null
    }

    /** When [e] is removed for good; an unreadable date counts as now (kept a full period from the next reconcile). */
    fun expiresAt(e: TrashEntry): Instant? = deletedAt(e)?.plus(Duration.ofDays(KEEP_DAYS))

    /** A date Q2I can count from: not before [MIN_PLAUSIBLE] and not more than a day after [now]. */
    private fun plausible(at: Instant, now: Instant) = !at.isBefore(MIN_PLAUSIBLE) && !at.isAfter(now.plus(FUTURE_SLACK))

    /** Nothing while the clock itself is implausible; never an entry with an implausible date or still moving in. */
    fun expired(index: TrashIndex, now: Instant): List<TrashEntry> {
        if (now.isBefore(MIN_PLAUSIBLE)) return emptyList()
        return index.items.filter { e ->
            val at = deletedAt(e)
            !e.pending && at != null && plausible(at, now) && expiresAt(e)?.let { it <= now } == true
        }
    }

    /**
     * Drops entries whose folder is gone or empty (a pending one only after [PENDING_KEEP]); adds an
     * originalPath=null entry for each folder without one (deleted now, so it is kept the full period). [onDisk]:
     * trash folder id → the item inside it (null when empty). Entries with an unreadable or implausible date get
     * [now] (when the clock itself is plausible), so they are kept a full period from here.
     */
    fun reconcile(index: TrashIndex, onDisk: Map<String, FileEntry?>, now: Instant): TrashIndex {
        val clockOk = !now.isBefore(MIN_PLAUSIBLE)
        val known = index.items.filter { e ->
            onDisk[e.id] != null || (e.pending && deletedAt(e)?.let { now.isBefore(it.plus(PENDING_KEEP)) && plausible(it, now) } == true)
        }.map { e ->
            val at = deletedAt(e)
            val date = if (clockOk && (at == null || !plausible(at, now))) now.toString() else e.deletedAt
            val item = onDisk[e.id] ?: return@map e.copy(deletedAt = date)
            e.copy(
                name = item.name,
                isDir = item.isDir,
                bytes = if (item.isDir) e.bytes else item.bytes,
                deletedAt = date,
                pending = false,
            )
        }
        val knownIds = known.map { it.id }.toSet()
        val found = onDisk.filter { (id, item) -> id !in knownIds && item != null && isValidId(id) }.map { (id, item) ->
            val i = requireNotNull(item)
            TrashEntry(id, null, i.name, i.isDir, i.bytes, now.toString())
        }
        return index.copy(items = (known + found).sortedByDescending { it.deletedAt })
    }

    /**
     * The folder an item goes back to: where it was, when Q2I may create files there (recreated if it is gone),
     * else Download. The caller picks a free name in it.
     */
    fun restoreDir(e: TrashEntry): String {
        val parent = e.originalPath?.let(FilePaths::checked)?.let(FilePaths::parent)
        return if (parent != null && FilePaths.mayCreateIn(parent) && !FilePaths.isUnder(parent, FilePaths.TRASH_DIR)) parent
        else FilePaths.DOWNLOAD
    }
}

/**
 * index.json inside the trash folder, so the trash survives a reinstall of Q2I. Atomic writes. Only the Files
 * screen writes it, under its operation lock; the methods are synchronized anyway.
 */
class TrashStore(private val dir: File) {
    private val file = File(dir, Trash.INDEX_NAME)

    /** Missing → empty. Unparsable → kept as index.json.bad and rebuilt from the folders by [Trash.reconcile]. */
    @Synchronized
    fun read(): TrashIndex {
        if (!file.isFile) return TrashIndex()
        val parsed = runCatching { Json.decodeFromString(TrashIndex.serializer(), file.readText()) }.getOrNull()
        if (parsed != null) return parsed
        val bad = File(dir, Trash.INDEX_NAME + ".bad")
        bad.delete()
        file.renameTo(bad)
        return TrashIndex()
    }

    @Synchronized
    fun update(change: (TrashIndex) -> TrashIndex): TrashIndex {
        val next = change(read())
        ensureDir()
        writeAtomically(dir, file, Json.encodeToString(TrashIndex.serializer(), next))
        return next
    }

    /** Creates the trash folder with a `.nomedia` file, so trashed screenshots vanish from galleries. */
    @Synchronized
    fun ensureDir() {
        dir.mkdirs()
        val noMedia = File(dir, ".nomedia")
        if (!noMedia.exists()) runCatching { noMedia.createNewFile() }
    }

    /** Trash folder id → the one item inside it (null when the folder is empty). Ignores other files. */
    @Synchronized
    fun scan(): Map<String, FileEntry?> = dir.listFiles().orEmpty()
        .filter { it.isDirectory && Trash.isValidId(it.name) }
        .associate { d ->
            // A partial is a move still under way (or an interrupted one), not the item.
            val item = d.listFiles().orEmpty().firstOrNull { FilePaths.isValidName(it.name) && !Partials.isPartial(it.name) }
            d.name to item?.let {
                val isDir = it.isDirectory
                FileEntry(Trash.itemPath(d.name, it.name), isDir, if (isDir) LocalFileOps.treeSize(it) else it.length(), it.lastModified() / 1000)
            }
        }
}
