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

    private val metaProcess = Regex("""^(com\.oculus|com\.meta|com\.facebook|horizonos)\.""")

    /** `ps -A -o NAME` → running process names (without the header). */
    fun processes(stdout: String): List<String> =
        stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && it != "NAME" }.toList()

    fun metaProcessCount(processes: List<String>): Int = processes.count { metaProcess.containsMatchIn(it) }

    /** Process name → package name (`com.foo:service` → `com.foo`). */
    fun processPackage(process: String): String = process.substringBefore(':')
}
