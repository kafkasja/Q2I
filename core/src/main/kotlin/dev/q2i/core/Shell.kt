package dev.q2i.core

data class ShellResult(val exitCode: Int, val stdout: String, val stderr: String = "") {
    val ok: Boolean get() = exitCode == 0 && !stdout.contains("Exception occurred") && !stderr.contains("Exception")
    val message: String get() = (stderr.ifBlank { stdout }).trim().lineSequence().firstOrNull().orEmpty()
}

/** A privileged shell on the headset (the ADB bridge in the app, a fake in tests). */
interface Shell {
    suspend fun run(cmd: String): ShellResult
}

/** Shell commands Q2I issues. Package names are validated before they reach a command line. */
object Commands {
    private val pkgName = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""")

    fun requireValid(pkg: String): String = pkg.also { require(pkgName.matches(it)) { "Invalid package name: $it" } }

    fun isValidPackage(pkg: String): Boolean = pkgName.matches(pkg)

    /** The RUN_ANY_IN_BACKGROUND modes `cmd appops set` accepts. Nothing else reaches a command line. */
    val runAnyInBackgroundModes = setOf("default", "allow", "ignore", "deny", "foreground")

    fun isValidMode(mode: String) = mode in runAnyInBackgroundModes

    const val LIST_DISABLED = "pm list packages -d"
    const val LIST_PROCESSES = "ps -A -o NAME"
    fun disable(pkg: String) = "pm disable-user --user 0 ${requireValid(pkg)}"
    fun enable(pkg: String) = "pm enable --user 0 ${requireValid(pkg)}"
    fun getBucket(pkg: String) = "am get-standby-bucket ${requireValid(pkg)}"
    fun setBucket(pkg: String, bucket: Int) = "am set-standby-bucket ${requireValid(pkg)} ${Buckets.name(bucket)}"
    fun getRunAnyInBackground(pkg: String) = "cmd appops get ${requireValid(pkg)} RUN_ANY_IN_BACKGROUND"

    /** `am get-standby-bucket` without a package lists every package as `pkg: bucket`. */
    const val GET_ALL_BUCKETS = "am get-standby-bucket"

    /** Stops every process of [pkg] (clean launch only; never for protected packages, see CleanLaunch.mayStop). */
    fun forceStop(pkg: String) = "am force-stop ${requireValid(pkg)}"

    /** Kills cached (idle) background processes only; the system decides what is safe. */
    const val KILL_ALL = "am kill-all"

    /** Starts a section of batched output (see [getRunAnyInBackgroundAll]). Never a valid package name. */
    const val SECTION = "@@Q2I@@"
    const val SECTION_END = "${SECTION}END"

    /**
     * One shell line that prints each package's RUN_ANY_IN_BACKGROUND mode after a `@@Q2I@@<pkg>`
     * header, then `@@Q2I@@END`. One round trip instead of one per package; the per-package output
     * is exactly what [getRunAnyInBackground] prints, so the same parser applies.
     */
    fun getRunAnyInBackgroundAll(pkgs: List<String>): String =
        pkgs.joinToString("; ", postfix = "; echo '$SECTION_END'") {
            "echo '$SECTION${requireValid(it)}'; ${getRunAnyInBackground(it)}"
        }

    /** Runs [cmds] as one shell line, stopping at the first failure. */
    fun allOf(cmds: List<String>): String = cmds.joinToString(" && ")
    fun setRunAnyInBackground(pkg: String, mode: String): String {
        require(isValidMode(mode)) { "Invalid background mode: $mode" }
        return "cmd appops set ${requireValid(pkg)} RUN_ANY_IN_BACKGROUND $mode"
    }
}

object Buckets {
    const val EXEMPT = 5
    const val ACTIVE = 10
    const val WORKING_SET = 20
    const val FREQUENT = 30
    const val RARE = 40
    const val RESTRICTED = 45
    const val NEVER = 50

    private val names = mapOf(ACTIVE to "active", WORKING_SET to "working_set", FREQUENT to "frequent", RARE to "rare", RESTRICTED to "restricted")

    /** Buckets the shell can set. Exempt and never are owned by the system. */
    fun isSettable(bucket: Int) = bucket in names

    fun name(bucket: Int): String = names[bucket] ?: error("Bucket $bucket cannot be set")
}
