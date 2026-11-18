package dev.q2i.core

/**
 * Hard-coded protection that holds regardless of the catalog. A bad catalog entry must never be
 * able to switch off the shell, runtime, guardian or Android itself.
 */
object Protection {
    private val exact = setOf(
        "android",
        "dev.q2i",
        "com.oculus.vrshell",
        "com.oculus.systemux",
        "com.oculus.systemdriver",
        "com.oculus.vrruntimeservice",
        "com.oculus.updater",
        "com.oculus.vrguardianservice",
        "com.meta.systemui",
        "horizonos.openxr.runtimebroker",
    )
    private val prefixes = listOf("com.android.", "com.oculus.os.", "com.oculus.guardian", "android.", "com.google.android.")

    /** Keywords that suggest a core hardware service. The catalog may lift these by listing the package as unprotected. */
    private val keywords = listOf("tracking", "input", "controller", "guardian", "runtime", "permission")

    fun isHardProtected(pkg: String): Boolean = pkg in exact || prefixes.any { pkg.startsWith(it) }

    fun isProtected(pkg: String, entry: CatalogEntry?): Boolean {
        if (isHardProtected(pkg)) return true
        if (entry == null || entry.protected || entry.risk == Risk.CRITICAL) return true
        val lower = pkg.lowercase()
        // A keyword match is only lifted when the catalog explicitly reviewed the package.
        return keywords.any { it in lower } && entry.allowed.isEmpty()
    }
}
