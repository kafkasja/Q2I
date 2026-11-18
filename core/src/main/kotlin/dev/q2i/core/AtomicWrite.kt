package dev.q2i.core

import java.io.File

/**
 * Writes [text] to [file] through a temp file in [dir] and a rename, so a crash never leaves half a file
 * behind. Same logic as StateStore's private writer.
 */
internal fun writeAtomically(dir: File, file: File, text: String) {
    dir.mkdirs()
    val tmp = File(dir, file.name + ".tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(file)) {
        file.delete()
        check(tmp.renameTo(file)) { "Could not write $file" }
    }
}
