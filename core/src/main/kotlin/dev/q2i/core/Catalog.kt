package dev.q2i.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Risk { @SerialName("safe") SAFE, @SerialName("low") LOW, @SerialName("medium") MEDIUM, @SerialName("high") HIGH, @SerialName("critical") CRITICAL }

/** What a profile does to a package. */
@Serializable
enum class ProfileAction { @SerialName("disable") DISABLE, @SerialName("sleep") SLEEP, @SerialName("keep") KEEP }

/** Actions the catalog allows Q2I to offer for a package. */
@Serializable
enum class Allowed { @SerialName("disable") DISABLE, @SerialName("sleep") SLEEP }

enum class Profile(override val id: String, override val title: String) : ProfileDef {
    MINIMAL("minimal", "Minimal"),
    BALANCED("balanced", "Balanced"),
    STOCK("stock", "Stock");

    override fun actionFor(entry: CatalogEntry): ProfileAction = entry.actionFor(this)

    companion object {
        fun fromId(id: String?): Profile? = entries.firstOrNull { it.id == id }
    }
}

@Serializable
data class CatalogEntry(
    val id: String,
    val label: String = id,
    val category: String = "other",
    val description: String = "",
    val breaks: String = "",
    val risk: Risk = Risk.CRITICAL,
    val protected: Boolean = true,
    val allowed: List<Allowed> = emptyList(),
    val profiles: Map<String, ProfileAction> = emptyMap(),
    val reenableOnDemand: Boolean = false,
) {
    fun actionFor(profile: Profile): ProfileAction = profiles[profile.id] ?: ProfileAction.KEEP
}

@Serializable
data class CatalogFile(
    val schema: Int,
    val device: String = "",
    val osBuild: String = "",
    val vrosBuild: Int? = null,
    val packages: List<CatalogEntry> = emptyList(),
)

/**
 * The package catalog for one OS build. Anything not listed is protected, and the hard
 * [Protection] rules apply on top of whatever the file says.
 */
class Catalog(val file: CatalogFile) {
    private val byId = file.packages.associateBy { it.id }

    val entries: Collection<CatalogEntry> get() = byId.values

    operator fun get(pkg: String): CatalogEntry? = byId[pkg]

    fun isProtected(pkg: String): Boolean = Protection.isProtected(pkg, byId[pkg])

    fun canDisable(pkg: String): Boolean = !isProtected(pkg) && Allowed.DISABLE in byId.getValue(pkg).allowed

    fun canSleep(pkg: String): Boolean = !isProtected(pkg) && Allowed.SLEEP in byId.getValue(pkg).allowed

    companion object {
        fun parse(json: String): Catalog = Catalog(Json.decodeFromString(CatalogFile.serializer(), json))

        /**
         * Picks the catalog for this device and OS build (ro.build.display.id). Horizon OS
         * updates can keep the same Android build, so a different vrosBuild still matches; the
         * exact one (or else the newest) is preferred. Callers show the mismatch to the user.
         */
        fun select(catalogs: List<Catalog>, device: String?, osBuild: String, vrosBuild: Int?): Catalog? =
            catalogs
                .filter { it.file.osBuild == osBuild && (device == null || it.file.device.isEmpty() || it.file.device == device) }
                .sortedWith(compareByDescending<Catalog> { it.file.vrosBuild == vrosBuild }.thenByDescending { it.file.vrosBuild ?: 0 })
                .firstOrNull()
    }

    /** True when this catalog was verified on a different Horizon OS version than [vrosBuild]. */
    fun verifiedOnOtherVersion(vrosBuild: Int?): Boolean =
        vrosBuild != null && file.vrosBuild != null && file.vrosBuild != vrosBuild
}
