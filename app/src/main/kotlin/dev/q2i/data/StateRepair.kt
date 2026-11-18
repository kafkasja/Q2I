package dev.q2i.data

import dev.q2i.core.StateStore
import dev.q2i.core.UpdateStore
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** "Set aside and start fresh" for a damaged state file: it is renamed, never deleted. */
object StateRepair {
    /** Only Q2I's own state files may be set aside. */
    val KNOWN = setOf(StateStore.SNAPSHOT, StateStore.APPLIED, StateStore.OVERRIDES, StateStore.PROFILES, UpdateStore.CONFIG)

    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

    /**
     * Renames [name] in [dir], and its `.bak` copy, to `<name>.damaged-<UTC time>` (`<name>.bak.damaged-<UTC time>`).
     * Returns the new files. Throws when [name] isn't a known state file or a rename fails.
     */
    fun setAside(dir: File, name: String, now: Instant): List<File> {
        require(name in KNOWN) { "Not a Q2I state file: $name" }
        val stamp = STAMP.format(now)
        return listOf(File(dir, name), File(dir, "$name.bak")).filter { it.isFile }.map { f ->
            var target = File(dir, "${f.name}.damaged-$stamp")
            var n = 1
            while (target.exists()) target = File(dir, "${f.name}.damaged-$stamp-${n++}")
            if (!f.renameTo(target)) throw IOException("Could not set ${f.name} aside")
            target
        }
    }
}
