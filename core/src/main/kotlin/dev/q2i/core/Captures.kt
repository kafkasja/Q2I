package dev.q2i.core

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A screenshot or recording, with the app it was taken in when the name says so. */
data class Capture(val entry: FileEntry, val pkg: String?, val takenEpochS: Long, val video: Boolean)

object Captures {
    /** Relative to ROOT; listed to depth 2 (VRChat uses month folders). */
    val ROOTS = listOf("Oculus/Screenshots", "Oculus/VideoShots", "Pictures/VRChat", "Pictures/HorizonPhotos")
    const val VRCHAT = "com.vrchat.oculus.quest"
    private val name = Regex("""^(.+)-(\d{8})-(\d{6})\.(jpg|jpeg|png|mp4)$""", RegexOption.IGNORE_CASE)
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

    fun rootPaths(): List<String> = ROOTS.map { "${FilePaths.ROOT}/$it" }

    /**
     * Null for anything but pictures and videos. The package comes from Meta's name pattern
     * `<package>-YYYYMMDD-HHMMSS.jpg` (time in [zone]); files in Pictures/VRChat belong to VRChat; otherwise
     * the time is the file's date.
     */
    fun parse(entry: FileEntry, zone: ZoneId): Capture? {
        if (entry.isDir) return null
        val video = when (entry.kind) {
            FileKind.IMAGE -> false
            FileKind.VIDEO -> true
            else -> return null
        }
        val m = name.matchEntire(entry.name)
        if (m != null) {
            val pkg = m.groupValues[1].takeIf(Commands::isValidPackage)
            val taken = try {
                LocalDateTime.parse(m.groupValues[2] + m.groupValues[3], stamp).atZone(zone).toEpochSecond()
            } catch (_: DateTimeException) {
                null
            }
            if (taken != null) return Capture(entry, pkg, taken, video)
        }
        val vrchat = FilePaths.isUnder(entry.path, "${FilePaths.ROOT}/Pictures/VRChat")
        return Capture(entry, if (vrchat) VRCHAT else null, entry.modifiedEpochS, video)
    }

    /** Newest first, grouped by month of the capture time in [zone]. */
    fun byMonth(captures: List<Capture>, zone: ZoneId): List<Pair<YearMonth, List<Capture>>> =
        captures.sortedWith(compareByDescending<Capture> { it.takenEpochS }.thenBy { it.entry.path })
            .groupBy { YearMonth.from(Instant.ofEpochSecond(it.takenEpochS).atZone(zone)) }
            .toList()

    /** Apps by number of captures, most first (ties by package), without captures of unknown apps. */
    fun topApps(captures: List<Capture>, max: Int): List<Pair<String, Int>> =
        captures.mapNotNull { it.pkg }.groupingBy { it }.eachCount().toList()
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first }).take(max)
}
