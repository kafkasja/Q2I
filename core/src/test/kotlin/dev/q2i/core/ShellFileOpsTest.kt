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

    private fun ops(shell: ScriptedShell, reserve: Long = 0) =
        ShellFileOps(shell, reserveBytes = reserve, random = { 0xabcL }, pause = {}) { cmd, t -> shell.run(cmd, t) }

    /** Answers the space probe ([free] bytes, mounts per path) and `du` ([kb]); everything else succeeds. */
    private fun device(free: Long, kb: Long, mounts: List<String>): (String) -> ShellResult = { cmd ->
        when {
            cmd.startsWith("echo \"@F") ->
                ShellResult(0, "@F $free 1\n" + mounts.withIndex().joinToString("") { (i, m) -> "@M$i $m\n" })
            cmd.startsWith("du -sk") -> ShellResult(0, "$kb\t/x\n")
            else -> ShellResult(0, "")
        }
    }

    private val part = ".q2ipart-0000000000000abc"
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
                dest to listOf(line("$dest/PlayerData.dat"), line("$dest/PlayerData (1).dat"), line("$dest/PlayerData (2).dat.q2ipart"))
                    .joinToString("\n"),
                "${FilePaths.ROOT}/Download" to line("${FilePaths.ROOT}/Download/PlayerData.dat"),
            ),
            device(free = 1_000_000, kb = 1, mounts = emptyList()),
        )
        val created = ok(ops(shell).copy("${FilePaths.ROOT}/Download/PlayerData.dat", dest))
        assertEquals("$dest/PlayerData (2).dat", created)
        val cp = shell.commands.last()
        assertTrue("cp -r -- '${FilePaths.ROOT}/Download/PlayerData.dat' '$dest/$part' && mv -- '$dest/$part' '$dest/PlayerData (2).dat'" in cp, cp)
        assertFalse(Regex("""cp -r -- \S+ '$dest/PlayerData\.dat'""").containsMatchIn(cp))
        assertTrue("rm -rf -- '$dest/$part'; exit 1" in cp, "a failed copy removes its own partial")
        assertTrue("if [ -e '$dest/$part' ]" in cp, "an existing name is never used as the partial")
        assertFalse("PlayerData (2).dat.q2ipart" in cp, "a user's file named *.q2ipart is never touched")
        assertTrue("-name '${Partials.GLOB}' -mmin +1440 -exec rm -rf {} +" in cp, "stale partials of earlier copies are swept")
        assertEquals(ShellFileOps.COPY_MS, shell.timeouts.last())
    }

    @Test fun copyRefusesWhenItDoesNotFit() = runBlocking {
        val shell = ScriptedShell(
            mutableMapOf(data to "", "${FilePaths.ROOT}/Download" to line("${FilePaths.ROOT}/Download/big.obb")),
            device(free = 5_000_000, kb = 4_000, mounts = emptyList()),
        )
        val r = assertIs<FileOpResult.Failed>(ops(shell, reserve = 2_000_000).copy("${FilePaths.ROOT}/Download/big.obb", data))
        assertEquals(FileFailure.NO_SPACE, r.failure, "4 MB + 2 MB reserve don't fit in 5 MB")
        assertTrue(shell.commands.none { it.contains("cp -r") })
    }

    @Test fun moveWithinOneMountIsARename() = runBlocking {
        val m = "${FilePaths.ROOT}/Android/data"
        val shell = ScriptedShell(
            mutableMapOf(data to line("$data/My.Songs", dir = true), "$data/old" to line("$data/old/My.Songs", dir = true)),
            device(free = 0, kb = 9_999_999, mounts = listOf(m, m)),
        )
        // A folder with a dot in its name gets the suffix at the end ("My.Songs (1)", not "My (1).Songs").
        assertEquals("$data/My.Songs (1)", ok(ops(shell).move("$data/old/My.Songs", data)))
        val mv = shell.commands.last()
        assertTrue(mv.endsWith("mv -- '$data/old/My.Songs' '$data/My.Songs (1)'"), mv)
        assertTrue(shell.commands.none { it.startsWith("du ") }, "a rename needs no free space")
    }

    @Test fun moveAcrossMountsChecksSpaceAndCopiesBeforeRemoving() = runBlocking {
        val trashItem = Trash.itemPath("1-0000000a", "PlayerData.dat")
        val dir = Trash.itemDir("1-0000000a")
        val mounts = listOf("${FilePaths.ROOT}/Android/data", "/storage/emulated")
        val shell = ScriptedShell(mutableMapOf(data to line("$data/PlayerData.dat"), dir to ""), device(free = 10_000, kb = 1, mounts = mounts))
        assertEquals(trashItem, ok(ops(shell).moveTo("$data/PlayerData.dat", trashItem)))
        assertEquals("mkdir -p -- '$dir'", shell.commands.first())
        val mv = shell.commands.last()
        val cp = mv.indexOf("cp -r -- '$data/PlayerData.dat' '$dir/$part'")
        val rename = mv.indexOf("mv -- '$dir/$part' '$trashItem'")
        val rm = mv.indexOf("rm -rf -- '$data/PlayerData.dat'")
        assertTrue(cp >= 0 && cp < rename && rename < rm, mv)

        val full = ScriptedShell(mutableMapOf(data to line("$data/PlayerData.dat"), dir to ""), device(free = 500, kb = 1, mounts = mounts))
        assertEquals(FileFailure.NO_SPACE, assertIs<FileOpResult.Failed>(ops(full).moveTo("$data/PlayerData.dat", trashItem)).failure)
        assertTrue(full.commands.none { "cp -r" in it })
    }

    @Test fun aTimedOutMoveIsWatchedUntilItFinishes() = runBlocking {
        val trashItem = Trash.itemPath("1-0000000a", "a.bin")
        val dir = Trash.itemDir("1-0000000a")
        var polls = 0
        val base = device(free = 10_000, kb = 1, mounts = listOf("${FilePaths.ROOT}/Android/data", "/storage/emulated"))
        val shell = ScriptedShell(mutableMapOf(data to line("$data/a.bin"), dir to "")) { cmd ->
            when {
                "cp -r" in cmd -> ShellResult(-1, "", BRIDGE_TIMED_OUT)
                cmd.startsWith("{ [ -e") -> when (++polls) {
                    1 -> ShellResult(0, "@SRC\n@PART\n")
                    2 -> ShellResult(0, "@SRC\n@DEST\n")
                    else -> ShellResult(0, "@DEST\n")
                }
                else -> base(cmd)
            }
        }
        assertEquals(trashItem, ok(ops(shell).moveTo("$data/a.bin", trashItem)))
        assertEquals(3, polls)
    }

    @Test fun progressAndProbeParsing() {
        assertEquals(MoveProgress.State.RUNNING, MoveProgress.state("@PART\n", hasSrc = false, hasPart = true))
        assertEquals(MoveProgress.State.DONE, MoveProgress.state("@DEST\n", hasSrc = false, hasPart = true))
        assertEquals(MoveProgress.State.STOPPED, MoveProgress.state("", hasSrc = true, hasPart = true))
        assertEquals(MoveProgress.State.RUNNING, MoveProgress.state("@SRC\n@DEST\n", hasSrc = true, hasPart = true))
        assertEquals(MoveProgress.State.DONE, MoveProgress.state("@DEST\n", hasSrc = true, hasPart = true))
        val p = SpaceProbe.parse("@F 36037954 4096\n@M0 /storage/emulated/0/Android/data\n@M1 \n", 2)
        assertEquals(36037954L * 4096, p.freeBytes)
        assertEquals(listOf("/storage/emulated/0/Android/data", null), p.mounts)
        assertEquals(null, SpaceProbe.parse("@F \n", 0).freeBytes)
        assertEquals(null, SpaceProbe.parse("@F ${Long.MAX_VALUE} 4096\n", 0).freeBytes, "no overflow")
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

    @Test fun shellCopyNeverRemovesAUsersPartNamedFile() = runBlocking {
        // A user's file that happens to be named like an old-style partial is left alone.
        val shell = ScriptedShell(
            mutableMapOf(
                data to listOf(line("$data/a.txt", bytes = 3), line("$data/a (1).txt.q2ipart", bytes = 9)).joinToString("\n"),
                "${FilePaths.ROOT}/Android/data/com.beatgames.beatsaber" to line(data, dir = true),
            ),
            device(free = 1_000_000, kb = 1, mounts = emptyList()),
        )
        assertEquals("$data/a (1).txt", ok(ops(shell).copy("$data/a.txt", data)))
        assertTrue(shell.commands.none { "rm -rf -- '$data/a (1).txt.q2ipart'" in it }, shell.commands.joinToString("\n"))
    }
}
