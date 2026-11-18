package dev.q2i.ui

import dev.q2i.core.SourceKind

/** A part of a screen that loads on its own (Health cards, the Files listing). */
sealed interface Section<out T> {
    data object Loading : Section<Nothing>
    data class Ready<T>(val value: T, val source: SourceKind) : Section<T>
    /** Shown with a Reconnect button: "Needs the system connection". */
    data class Unavailable(val reason: String) : Section<Nothing>
    data class Failed(val message: String) : Section<Nothing>
}
