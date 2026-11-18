package dev.q2i.core

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ShellFileOpsTest {
    private val data = "${FilePaths.ROOT}/Android/data/com.beatgames.beatsaber/files"

    /** Records commands; answers listings from [listings] and everything else with [answer]. */
    private class ScriptedShell(
        val listings: MutableMap<String, String> = mutableMapOf(),
        var answer: (String) -> ShellResult = { ShellResult(0, "") },
    ) : Shell {
        val commands = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()
        override suspend fun run(cmd: String): ShellResult = run(cmd, 0)
        fun run(cmd: String, timeout: Long): ShellResult {
            commands += cmd
            timeouts += timeout
            listings.entries.firstOrNull { cmd == FileListing.listCommand(it.key) }?.let { return ShellResult(0, it.value) }
            return answer(cmd)
        }
    }

    private fun ops(shell: ScriptedShell) = ShellFileOps(shell) { cmd, t -> shell.run(cmd, t) }
    private fun line(path: String, dir: Boolean = false, bytes: Long = 10) = "${if (dir) "directory" else "regular file"}|$bytes|1700000000|$path"
    private fun <T> ok(x: FileOpResult<T>): T = assertIs<FileOpResult.Ok<T>>(x).value

    @Test fun listIgnoresExceptionText() = runBlocking {
        val shell = ScriptedShell(mutableMapOf(data to line("$data/Exception occurred while executing.txt")))
        val entries = ok(ops(shell).list(data))
        assertEquals(listOf("Exception occurred while executing.txt"), entries.map { it.name })
        assertEquals(listOf(ShellFileOps.LIST_MS), shell.timeouts)
    }

    @Test fun quotingAndRename() = runBlocking {
        val shell = ScriptedShell()
        assertEquals("$data/it's.txt", ok(ops(shell).rename("$data/a.txt", "it's.txt")))
        val cmd = shell.commands.single()
        assertTrue("mv -- '$data/a.txt' '$data/it'\\''s.txt'" in cmd, cmd)
        assertTrue(cmd.startsWith("if [ -e '$data/it'\\''s.txt' ]"), cmd)
    }

    @Test fun copyNeverTargetsAnExistingName() = runBlocking {
        val dest = "${FilePaths.ROOT}/Android/data/com.beatgames.beatsaber/files"
        val shell = ScriptedShell(
            mutableMapOf(
                dest to listOf(line("$dest/PlayerData.dat"), line("$dest/PlayerData (1).dat")).joinToString("\n"),
                "${FilePaths.ROOT}/Download" to line("${FilePaths.ROOT}/Download/PlayerData.dat"),
            ),
        )
        val created = ok(ops(shell).copy("${FilePaths.ROOT}/Download/PlayerData.dat", dest))
        assertEquals("$dest/PlayerData (2).dat", created)
        val cp = shell.commands.last()
        assertTrue("cp -r -- '${FilePaths.ROOT}/Download/PlayerData.dat' '$dest/PlayerData (2).dat.q2ipart'" in cp, cp)
        assertFalse(Regex("""cp -r -- \S+ '$dest/PlayerData\.dat'""").containsMatchIn(cp))
        assertTrue("rm -rf -- '$dest/PlayerData (2).dat.q2ipart'; exit 1" in cp, "a failed copy removes its part file")
        assertEquals(ShellFileOps.COPY_MS, shell.timeouts.last())
    }

    @Test fun failuresMapToPlainReasons() = runBlocking {
        val shell = ScriptedShell()
        val o = ops(shell)
        shell.answer = { ShellResult(-1, "", BRIDGE_NOT_CONNECTED) }
        assertEquals(FileFailure.NEEDS_BRIDGE, assertIs<FileOpResult.Failed>(o.list(data)).failure)
        assertEquals(FileFailure.NEEDS_BRIDGE, assertIs<FileOpResult.Failed>(o.mkdir(data, "x")).failure)
        shell.answer = { ShellResult(1, "${ShellFileOps.EXISTS_MARK}\n") }
        assertEquals(FileFailure.EXISTS, assertIs<FileOpResult.Failed>(o.mkdir(data, "x")).failure)
        shell.answer = { ShellResult(1, "mv: '$data/a': No such file or directory\n") }
        assertEquals(FileFailure.NOT_FOUND, assertIs<FileOpResult.Failed>(o.rename("$data/a", "b")).failure)
        shell.answer = { ShellResult(1, "cp: write: No space left on device\n") }
        shell.listings[data] = ""
        shell.listings["${FilePaths.ROOT}/Download"] = line("${FilePaths.ROOT}/Download/a")
        assertEquals(FileFailure.NO_SPACE, assertIs<FileOpResult.Failed>(o.copy("${FilePaths.ROOT}/Download/a", data)).failure)
        shell.answer = { ShellResult(1, "find: '$data': Permission denied\n") }
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(o.list("$data/x")).failure)
        shell.answer = { ShellResult(1, "weird\n") }
        assertEquals(FileFailure.IO, assertIs<FileOpResult.Failed>(o.deleteForever("$data/x")).failure)
    }

    @Test fun rulesAreCheckedBeforeAnyCommand() = runBlocking {
        val shell = ScriptedShell()
        val o = ops(shell)
        assertIs<FileOpResult.Failed>(o.rename("${FilePaths.ROOT}/Android/data/com.oculus.vrshell/files/x", "y"))
        assertIs<FileOpResult.Failed>(o.deleteForever("${FilePaths.ROOT}/Android/data/com.beatgames.beatsaber"))
        assertIs<FileOpResult.Failed>(o.mkdir("${FilePaths.ROOT}/Android/obb", "com.x.y"))
        assertIs<FileOpResult.Failed>(o.moveTo("$data/a", "${FilePaths.ROOT}/Download/a"))
        assertIs<FileOpResult.Failed>(o.rename("$data/a", "b\nc"))
        assertEquals(emptyList(), shell.commands)
    }

    @Test fun trashMoveCreatesTheFolder() = runBlocking {
        val shell = ScriptedShell()
        val dest = Trash.itemPath("1-0000000a", "PlayerData.dat")
        assertEquals(dest, ok(ops(shell).moveTo("$data/PlayerData.dat", dest)))
        assertTrue("mkdir -p -- '${Trash.itemDir("1-0000000a")}' && mv -- '$data/PlayerData.dat' '$dest'" in shell.commands.single())
    }
}
