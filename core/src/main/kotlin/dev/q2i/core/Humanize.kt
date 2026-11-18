package dev.q2i.core

import java.time.Duration
import java.time.Instant
import java.util.Locale

/** "3.2 GB" (decimal units, like Android's own storage screens). */
fun formatBytes(bytes: Long): String {
    if (bytes < 1000) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = bytes / 1000.0
    var i = 0
    while (v >= 1000 && i < units.lastIndex) { v /= 1000; i++ }
    return if (v >= 100) "${v.toLong()} ${units[i]}" else String.format(Locale.US, "%.1f %s", v, units[i])
}

/** "just now", "2 min ago", "3 h ago", "yesterday", "5 days ago". */
fun relativeTime(then: Instant, now: Instant): String {
    val d = Duration.between(then, now)
    return when {
        d.toMinutes() < 1 -> "just now"
        d.toMinutes() < 60 -> "${d.toMinutes()} min ago"
        d.toHours() < 24 -> "${d.toHours()} h ago"
        d.toDays() < 2 -> "yesterday"
        else -> "${d.toDays()} days ago"
    }
}

/** A log entry as one plain sentence, e.g. "Put Horizon Worlds into deep sleep". */
fun describe(entry: LogEntry, label: (String) -> String): String {
    val name = entry.pkg?.let(label)
    val text = when (entry.kind) {
        LogKind.disable -> "Turned off $name"
        LogKind.enable -> "Turned $name back on"
        LogKind.sleep -> "Put $name into deep sleep"
        LogKind.wake -> "Woke up $name"
        LogKind.restore -> if (name != null) "Restored $name to how it was" else entry.detail
        LogKind.prop -> "Changed a setting: ${entry.detail}"
        LogKind.drift -> entry.detail
        LogKind.info, LogKind.error -> entry.detail
    }
    return if (entry.ok || entry.kind == LogKind.error) text else "Could not do: $text (${entry.detail})"
}
