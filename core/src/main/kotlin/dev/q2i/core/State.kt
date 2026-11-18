package dev.q2i.core

import kotlinx.serialization.Serializable

/** Original state of a package before Q2I changed anything. */
@Serializable
data class PackageState(
    val enabled: Boolean,
    val bucket: Int? = null,
    val runAnyInBackground: String = "default",
)

@Serializable
data class Snapshot(
    val schema: Int = 1,
    val takenAt: String,
    val osBuild: String,
    val packages: Map<String, PackageState> = emptyMap(),
)

/** What Q2I currently has applied. `profile` is optional and only informative. */
@Serializable
data class Applied(
    val schema: Int = 1,
    val disabled: List<String> = emptyList(),
    val sleeping: List<String> = emptyList(),
    val props: Map<String, String> = emptyMap(),
    val profile: String? = null,
)

@Serializable
enum class LogKind { disable, enable, sleep, wake, prop, restore, drift, info, error }

@Serializable
/** Who made a change. `auto`: Q2I on its own (sleep guard, keep-awake for a download it found). */
enum class LogBy { user, profile, boot, drift, restore, auto }

@Serializable
data class LogEntry(
    val t: String,
    val kind: LogKind,
    val pkg: String? = null,
    val detail: String = "",
    val by: LogBy = LogBy.user,
    val ok: Boolean = true,
)
