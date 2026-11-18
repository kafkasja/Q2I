package dev.q2i.core

/** Parsers for the output of the shell commands in [Commands]. */
object Parsers {
    /** `pm list packages -d` → set of disabled package names. */
    fun disabledPackages(stdout: String): Set<String> =
        stdout.lineSequence().map { it.trim() }.filter { it.startsWith("package:") }.map { it.removePrefix("package:") }.toSet()

    /** `am get-standby-bucket <pkg>` → bucket number, or null for errors and unknown packages. */
    fun standbyBucket(stdout: String): Int? = stdout.trim().lineSequence().firstOrNull()?.trim()?.toIntOrNull()

    /** `cmd appops get <pkg> RUN_ANY_IN_BACKGROUND` → mode (`default` when nothing is set or the mode is unknown). */
    fun runAnyInBackground(stdout: String): String =
        Regex("""RUN_ANY_IN_BACKGROUND: (\w+)""").find(stdout)?.groupValues?.get(1)
            ?.takeIf(Commands::isValidMode) ?: "default"

    /** `am get-standby-bucket` (no package) → bucket per package. Lines that aren't `pkg: N` are skipped. */
    fun allBuckets(stdout: String): Map<String, Int> = stdout.lineSequence().mapNotNull { line ->
        val m = bucketLine.matchEntire(line.trim()) ?: return@mapNotNull null
        m.groupValues[2].toIntOrNull()?.let { m.groupValues[1] to it }
    }.toMap()

    private val bucketLine = Regex("""^([A-Za-z][A-Za-z0-9_.]*): (-?\d+)$""")

    /**
     * Output of [Commands.getRunAnyInBackgroundAll] → mode per package (unknown packages and
     * unknown modes read as `default`, as [runAnyInBackground] does). Null when the END marker is
     * missing: the output was cut off, so none of it can be trusted.
     */
    fun runAnyInBackgroundAll(stdout: String): Map<String, String>? {
        val lines = stdout.lines().map { it.trim() }
        if (Commands.SECTION_END !in lines) return null
        val out = mutableMapOf<String, String>()
        var pkg: String? = null
        val body = StringBuilder()
        fun flush() {
            pkg?.let { out[it] = runAnyInBackground(body.toString()) }
            body.setLength(0)
        }
        for (line in lines) {
            if (line.startsWith(Commands.SECTION)) {
                flush()
                pkg = line.removePrefix(Commands.SECTION).takeIf { it != "END" }
                if (pkg == null) break
            } else if (pkg != null) {
                body.append(line).append('\n')
            }
        }
        return out
    }

    private val metaProcess = Regex("""^(com\.oculus|com\.meta|com\.facebook|horizonos)\.""")

    /** `ps -A -o NAME` → running process names (without the header). */
    fun processes(stdout: String): List<String> =
        stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && it != "NAME" }.toList()

    fun metaProcessCount(processes: List<String>): Int = processes.count { metaProcess.containsMatchIn(it) }

    /** Process name → package name (`com.foo:service` → `com.foo`). */
    fun processPackage(process: String): String = process.substringBefore(':')
}
