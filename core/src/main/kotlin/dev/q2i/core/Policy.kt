package dev.q2i.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What the user wants for one package, regardless of profile. An override always wins over the
 * active profile, in plans, in drift re-apply and in suggestions. Protection still wins over it.
 */
@Serializable
enum class Override(val title: String) {
    @SerialName("follow") FOLLOW_PROFILE("Follow profile"),
    @SerialName("keep_on") KEEP_ON("Keep on"),
    @SerialName("sleep") SLEEP("Deep sleep"),
    @SerialName("off") OFF("Turn off");

    val action: ProfileAction?
        get() = when (this) {
            FOLLOW_PROFILE -> null
            KEEP_ON -> ProfileAction.KEEP
            SLEEP -> ProfileAction.SLEEP
            OFF -> ProfileAction.DISABLE
        }
}

/** overrides.json. FOLLOW_PROFILE is the default and is never stored. */
@Serializable
data class OverridesFile(
    val schema: Int = 1,
    val overrides: Map<String, Override> = emptyMap(),
)

/** A built-in [Profile] or a user's [CustomProfile]. */
interface ProfileDef {
    val id: String
    val title: String
    fun actionFor(entry: CatalogEntry): ProfileAction
}

/** A user-named profile: a built-in base plus per-package actions that replace the base's. */
@Serializable
data class CustomProfile(
    override val id: String,
    val name: String,
    val base: String = Profile.BALANCED.id,
    val actions: Map<String, ProfileAction> = emptyMap(),
) : ProfileDef {
    override val title: String get() = name
    val baseProfile: Profile get() = Profile.fromId(base) ?: Profile.STOCK
    override fun actionFor(entry: CatalogEntry): ProfileAction = actions[entry.id] ?: entry.actionFor(baseProfile)
}

/** profiles.json */
@Serializable
data class ProfilesFile(
    val schema: Int = 1,
    val profiles: List<CustomProfile> = emptyList(),
)

object Profiles {
    const val CUSTOM_PREFIX = "custom-"

    /** Resolves an id from applied.json to a built-in or custom profile, or null. */
    fun resolve(id: String?, custom: List<CustomProfile>): ProfileDef? =
        Profile.fromId(id) ?: custom.firstOrNull { it.id == id }

    /** A fresh id that is not in [existing]. */
    fun newId(existing: List<CustomProfile>): String {
        var n = existing.size + 1
        while (existing.any { it.id == "$CUSTOM_PREFIX$n" }) n++
        return "$CUSTOM_PREFIX$n"
    }
}

/** Why a package ends up in the state it does. */
enum class Source { USER, PROFILE, DEFAULT, PROTECTED, LIMITED }

/**
 * The state Q2I aims for: [action] after overrides, profile, protection and catalog limits.
 * [requested] is what the override or profile asked for before any limit was applied.
 */
data class Resolution(
    val action: ProfileAction,
    val source: Source,
    val requested: ProfileAction,
    val profile: ProfileDef?,
    val override: Override,
) {
    /** Plain-language reason, e.g. "Off because of the Minimal profile" or "Kept on by you". */
    fun describe(): String {
        val p = profile?.title ?: "Stock"
        return when (source) {
            Source.USER -> when (action) {
                ProfileAction.KEEP -> "Kept on by you"
                ProfileAction.SLEEP -> "In deep sleep because you chose it"
                ProfileAction.DISABLE -> "Off because you turned it off"
            }
            Source.PROFILE -> when (action) {
                ProfileAction.KEEP -> "On: the $p profile keeps it on"
                ProfileAction.SLEEP -> "In deep sleep because of the $p profile"
                ProfileAction.DISABLE -> "Off because of the $p profile"
            }
            Source.DEFAULT -> "On: the $p profile keeps it on"
            Source.PROTECTED -> "On: protected, so Q2I never changes it"
            Source.LIMITED -> when (action) {
                ProfileAction.KEEP -> "On: this app can't be changed that way"
                ProfileAction.SLEEP -> "In deep sleep: turning it off isn't allowed, so it sleeps instead"
                ProfileAction.DISABLE -> "Off"
            }
        }
    }
}

object Policy {
    /**
     * Decides the target for [pkg]. Order: override, then profile, then protection and catalog
     * limits. [userApp] marks a third-party app, which may be deep-slept without a catalog entry.
     */
    fun resolve(
        pkg: String,
        catalog: Catalog?,
        profile: ProfileDef?,
        override: Override,
        userApp: Boolean = false,
    ): Resolution {
        val e = catalog?.get(pkg)
        val requested: ProfileAction
        val source: Source
        val fromOverride = override.action
        if (fromOverride != null) {
            requested = fromOverride
            source = Source.USER
        } else {
            requested = if (e != null && profile != null) profile.actionFor(e) else ProfileAction.KEEP
            source = if (requested == ProfileAction.KEEP) Source.DEFAULT else Source.PROFILE
        }
        fun r(action: ProfileAction, s: Source) = Resolution(action, s, requested, profile, override)
        if (requested == ProfileAction.KEEP) {
            return r(ProfileAction.KEEP, if (source == Source.USER || !isLocked(pkg, catalog, userApp)) source else Source.PROTECTED)
        }
        if (e == null) {
            val sleepable = userApp && !Protection.isHardProtected(pkg) && !DebloatEngine.isMetaPackage(pkg)
            return when {
                sleepable && requested == ProfileAction.SLEEP -> r(ProfileAction.SLEEP, source)
                sleepable -> r(ProfileAction.KEEP, Source.LIMITED)
                else -> r(ProfileAction.KEEP, Source.PROTECTED)
            }
        }
        catalog!!
        if (catalog.isProtected(pkg)) return r(ProfileAction.KEEP, Source.PROTECTED)
        var target = requested
        if (target == ProfileAction.DISABLE && !catalog.canDisable(pkg)) {
            target = if (catalog.canSleep(pkg)) ProfileAction.SLEEP else ProfileAction.KEEP
        }
        if (target == ProfileAction.SLEEP && !catalog.canSleep(pkg)) target = ProfileAction.KEEP
        return r(target, if (target == requested) source else Source.LIMITED)
    }

    /** True when Q2I never changes [pkg] (and so no override can be set). */
    fun isLocked(pkg: String, catalog: Catalog?, userApp: Boolean): Boolean =
        if (userApp && catalog?.get(pkg) == null) Protection.isHardProtected(pkg) || DebloatEngine.isMetaPackage(pkg)
        else catalog == null || catalog.isProtected(pkg)

    /** Which overrides may be offered for [pkg]; FOLLOW_PROFILE is always allowed. */
    fun allowedOverrides(pkg: String, catalog: Catalog?, userApp: Boolean): Set<Override> {
        if (isLocked(pkg, catalog, userApp)) return setOf(Override.FOLLOW_PROFILE)
        val e = catalog?.get(pkg)
        return buildSet {
            add(Override.FOLLOW_PROFILE)
            add(Override.KEEP_ON)
            if (e == null || Allowed.SLEEP in e.allowed) add(Override.SLEEP)
            if (e != null && Allowed.DISABLE in e.allowed) add(Override.OFF)
        }
    }

    /** Why [o] can't be set for [pkg], or null if it can. */
    fun overrideRefusal(pkg: String, o: Override, catalog: Catalog?, userApp: Boolean): String? = when {
        o == Override.FOLLOW_PROFILE -> null
        isLocked(pkg, catalog, userApp) -> DebloatEngine.PROTECTED
        o !in allowedOverrides(pkg, catalog, userApp) ->
            if (o == Override.OFF) "The catalog does not allow turning this off" else "The catalog does not allow deep sleep for this"
        else -> null
    }
}
