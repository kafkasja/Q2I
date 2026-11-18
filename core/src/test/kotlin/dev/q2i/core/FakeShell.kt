package dev.q2i.core

/** A tiny model of the headset's package manager, standby buckets and app ops. */
class FakeShell(states: Map<String, PackageState> = emptyMap()) : Shell {
    val state = states.toMutableMap()
    /** Every single command, with batched lines split into their parts. */
    val commands = mutableListOf<String>()
    /** Shell round trips (calls to [run]), each possibly a batched line. */
    var roundTrips = 0
    var processes = listOf<String>()
    val failOn = mutableSetOf<String>()
    /** Commands (by prefix) that exit 0 but change nothing, as a package manager that ignores the request. */
    val ignoreOn = mutableSetOf<String>()
    /** Commands (by prefix) that take effect but then report a timeout (exit -1), as the bridge does. */
    val timeoutAfter = mutableSetOf<String>()
    /** pm prints "Package x new state: ..." after disable / enable, as on the headset. */
    var pmPrintsState = true

    override suspend fun run(cmd: String): ShellResult {
        roundTrips++
        // `a && b` stops at the first failure; `a; b` runs everything and reports the last exit code.
        if (" && " in cmd) {
            val out = StringBuilder()
            var last = ShellResult(0, "")
            for (part in cmd.split(" && ")) {
                last = one(part)
                out.append(last.stdout)
                if (last.exitCode != 0) break
            }
            return ShellResult(last.exitCode, out.toString(), last.stderr)
        }
        if ("; " in cmd) {
            val parts = cmd.split("; ").map(::one)
            return ShellResult(parts.last().exitCode, parts.joinToString("") { it.stdout + it.stderr })
        }
        return one(cmd)
    }

    private fun one(cmd: String): ShellResult {
        commands += cmd
        if (failOn.any { cmd.startsWith(it) }) return ShellResult(1, "", "Error: failed")
        if (ignoreOn.any { cmd.startsWith(it) }) return ShellResult(0, "")
        if (timeoutAfter.any { cmd.startsWith(it) }) {
            timeoutAfter.removeAll { cmd.startsWith(it) }
            one(cmd)
            commands.removeAt(commands.lastIndex)
            return ShellResult(-1, "", "The headset didn't answer in time")
        }
        val a = cmd.split(" ")
        fun pkgState(p: String) = state[p]
        return when {
            cmd == Commands.LIST_DISABLED ->
                ShellResult(0, state.filterValues { !it.enabled }.keys.sorted().joinToString("\n") { "package:$it" })
            cmd == Commands.LIST_PROCESSES -> ShellResult(0, (listOf("NAME") + processes).joinToString("\n"))
            cmd.startsWith("pm disable-user") -> update(a.last()) { it.copy(enabled = false) }.withState(a.last(), "disabled-user")
            cmd.startsWith("pm enable") -> update(a.last()) { it.copy(enabled = true) }.withState(a.last(), "enabled")
            cmd.startsWith("echo '") -> ShellResult(0, cmd.removePrefix("echo '").removeSuffix("'") + "\n")
            cmd == Commands.GET_ALL_BUCKETS ->
                ShellResult(0, state.filterValues { it.bucket != null }.entries.joinToString("\n") { "${it.key}: ${it.value.bucket}" })
            cmd.startsWith("am get-standby-bucket") -> pkgState(a[2])?.let { ShellResult(0, "${it.bucket}\n") } ?: missing(a[2])
            cmd.startsWith("am set-standby-bucket") -> update(a[2]) { it.copy(bucket = bucketOf(a[3])) }
            cmd.startsWith("cmd appops get") -> pkgState(a[3])?.let {
                if (it.runAnyInBackground == "default") ShellResult(0, "No operations.\nDefault mode: allow\n")
                else ShellResult(0, "RUN_ANY_IN_BACKGROUND: ${it.runAnyInBackground}; time=+1m ago\n")
            } ?: missing(a[3])
            cmd.startsWith("cmd appops set") -> update(a[3]) { it.copy(runAnyInBackground = a[5]) }
            cmd.startsWith("am force-stop ") -> ShellResult(0, "")
            cmd == Commands.KILL_ALL -> ShellResult(0, "")
            else -> ShellResult(127, "", "unknown command")
        }
    }

    private fun update(pkg: String, f: (PackageState) -> PackageState): ShellResult {
        val s = state[pkg] ?: return missing(pkg)
        state[pkg] = f(s)
        return ShellResult(0, "")
    }

    private fun ShellResult.withState(pkg: String, state: String) =
        if (exitCode == 0 && pmPrintsState) copy(stdout = "Package $pkg new state: $state\n") else this

    private fun missing(pkg: String) =
        ShellResult(255, "\nException occurred while executing: Unknown package: $pkg\n")

    private fun bucketOf(name: String) = when (name) {
        "active" -> 10; "working_set" -> 20; "frequent" -> 30; "rare" -> 40; "restricted" -> 45
        else -> name.toInt()
    }
}
