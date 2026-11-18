package dev.q2i.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.LocalDate

/**
 * Quest 2's remaining software support, per Meta's announcement of 2 November 2026. Every date the UI shows comes
 * from here, so a correction is one edit.
 */
object SupportTimeline {
    val ANNOUNCED: LocalDate = LocalDate.of(2026, 11, 2)
    const val FINAL_FEATURE_VERSION = "v2.13"

    /** `ro.vros.build.version` of v2.13 (the test headset reports 210 on v2.10). */
    const val FINAL_FEATURE_VROS = 213
    const val FINAL_FEATURE_ROLLOUT = "January to March 2027"
    val ROLLOUT_START: LocalDate = LocalDate.of(2027, 1, 1)
    val ROLLOUT_END: LocalDate = LocalDate.of(2027, 3, 31)
    const val SECURITY_FIXES_UNTIL = "December 2027"

    /** After this day Meta ships nothing more for Quest 2. */
    val SUPPORT_ENDS: LocalDate = LocalDate.of(2027, 12, 31)

    /** "v2.10" for 210; null when the build number doesn't look like a Horizon OS version. */
    fun versionName(vros: Int?): String? = vros?.takeIf { it in 200..999 }?.let { "v${it / 100}.${it % 100}" }

    /** Feature updates still due after [vros] (0 from v2.13 on); null when the version is unknown. */
    fun featureUpdatesLeft(vros: Int?): Int? = vros?.takeIf { it in 200..999 }?.let { (FINAL_FEATURE_VROS - it).coerceAtLeast(0) }
}

/** The user's long-term answer to Meta's last updates. Null in updates.json = not chosen yet. */
@Serializable
enum class UpdatePlan {
    /** Pause stays on; a reminder every 3 months (Meta's security fixes are quarterly). */
    @SerialName("stay") STAY,

    /** Pause stays on until this Q2I has a checked catalog for a newer Horizon OS version, then it lets updates through. */
    @SerialName("when_supported") WHEN_SUPPORTED,

    /** Meta updates as usual. */
    @SerialName("always") ALWAYS,
}

object UpdatePlanner {
    /**
     * The lowest Horizon OS version newer than [current] that a bundled catalog covers, or null. Q2I only learns
     * which version Meta offers after the download, so "supported" means: Q2I already knows a newer version.
     */
    fun supportedTarget(bundled: Collection<Int>, current: Int?): Int? =
        if (current == null) null else bundled.filter { it > current }.minOrNull()

    /** Whether the plan opens an update window now. */
    fun shouldOpen(c: UpdatesConfig, target: Int?): Boolean =
        c.plan == UpdatePlan.WHEN_SUPPORTED && c.osMode == OsUpdateMode.PAUSED && target != null
}

/** Installed and disabled packages at one moment (all users' view of user 0, from `pm list packages`). */
@Serializable
data class PackageListSnapshot(
    val build: String,
    val vros: Int? = null,
    val takenAt: String,
    val installed: List<String> = emptyList(),
    val disabled: List<String> = emptyList(),
)

/** What changed among Meta's packages between two system builds. */
@Serializable
data class MetaChanges(
    val fromBuild: String,
    val toBuild: String,
    val fromVros: Int? = null,
    val toVros: Int? = null,
    val snapshotAt: String,
    val detectedAt: String,
    val added: List<String> = emptyList(),
    val removed: List<String> = emptyList(),
    /** Disabled before the update, on after it. */
    val reEnabled: List<String> = emptyList(),
    /** On before the update, disabled after it (Meta switched them off). */
    val turnedOff: List<String> = emptyList(),
    val seen: Boolean = false,
) {
    val isEmpty: Boolean get() = added.isEmpty() && removed.isEmpty() && reEnabled.isEmpty() && turnedOff.isEmpty()
}

/** update-history.json: the package list of the current build, and the last build change found. */
@Serializable
data class UpdateHistory(
    val schema: Int = 1,
    val snapshot: PackageListSnapshot? = null,
    val lastChanges: MetaChanges? = null,
)

object PackageDiff {
    /** Meta's packages only: apps the user installed between the snapshot and the update are not Meta's changes. */
    fun between(
        before: PackageListSnapshot,
        after: PackageListSnapshot,
        detectedAt: String,
        isMeta: (String) -> Boolean = DebloatEngine::isMetaPackage,
    ): MetaChanges {
        val b = before.installed.filter(isMeta).toSet()
        val a = after.installed.filter(isMeta).toSet()
        val bOff = before.disabled.filter(isMeta).toSet()
        val aOff = after.disabled.filter(isMeta).toSet()
        return MetaChanges(
            fromBuild = before.build, toBuild = after.build, fromVros = before.vros, toVros = after.vros,
            snapshotAt = before.takenAt, detectedAt = detectedAt,
            added = (a - b).sorted(),
            removed = (b - a).sorted(),
            reEnabled = ((bOff intersect a) - aOff).sorted(),
            turnedOff = ((aOff intersect b) - bOff).sorted(),
        )
    }
}
