package dev.q2i.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** A tiny file system that understands exactly the commands [SaveBackup] sends. */
private class FsShell : Shell {
    val files = sortedMapOf<String, Long>()
    val contents = mutableMapOf<String, String>()
    val dirs = sortedSetOf<String>()
    var freeBytes = 10_000_000_000L
    val failCopy = mutableSetOf<String>()
    var connected = true
    val log = mutableListOf<String>()

    private fun quoted(s: String) = Regex("'([^']*)'").findAll(s).map { it.groupValues[1] }.toList()

    fun exists(p: String) = p in dirs || p in files || files.keys.any { it.startsWith("$p/") } || dirs.any { it.startsWith("$p/") }

    fun addFile(p: String, bytes: Long) {
        files[p] = bytes
        var d = p.substringBeforeLast('/')
        while (d.length > FilePaths.ROOT.length) { dirs += d; d = d.substringBeforeLast('/') }
    }

    override suspend fun run(cmd: String): ShellResult {
        log += cmd
        if (!connected) return ShellResult(-1, "", BRIDGE_NOT_CONNECTED)
        val q = quoted(cmd)
        return when {
            cmd.startsWith("if [ -d ") && SaveRules.FOUND_MARK in cmd -> {
                val d = q[0]
                if (d !in dirs) ShellResult(0, "") else ShellResult(
                    0, SaveRules.FOUND_MARK + "\n" + files.filterKeys { it.startsWith("$d/") }.entries.joinToString("\n") { "${it.value}|${it.key}" },
                )
            }
            cmd.startsWith("echo \"@F") -> ShellResult(0, "@F ${freeBytes / 4096} 4096\n")
            cmd.startsWith("find ") && "-maxdepth 1" in cmd -> {
                val d = q[0]
                val kids = (dirs + files.keys).filter { it.startsWith("$d/") && '/' !in it.removePrefix("$d/") }
                ShellResult(0, kids.joinToString("\n") { "directory|0|0|$it" })
            }
            cmd.startsWith("[ -d ") -> ShellResult(0, if (q[0] in dirs) "present" else "absent")
            cmd.startsWith("printf") -> { contents[q[2]] = q[1]; addFile(q[2], q[1].length.toLong()); ShellResult(0, "") }
            cmd.startsWith("if [ -e ") && " mv -- " in cmd -> {
                val (_, from, to) = q
                if (exists(to)) return ShellResult(1, "")
                files.keys.filter { it.startsWith("$from/") }.forEach { files[to + it.removePrefix(from)] = files.remove(it)!! }
                contents.keys.filter { it.startsWith("$from/") }.forEach { contents[to + it.removePrefix(from)] = contents.remove(it)!! }
                dirs.filter { it == from || it.startsWith("$from/") }.forEach { dirs.remove(it); dirs += to + it.removePrefix(from) }
                ShellResult(0, "")
            }
            cmd.startsWith("rm -rf -- ") -> {
                val p = q[0]
                files.keys.removeIf { it == p || it.startsWith("$p/") }
                dirs.removeIf { it == p || it.startsWith("$p/") }
                ShellResult(0, "")
            }
            cmd.startsWith("am force-stop") -> ShellResult(0, "")
            else -> {
                // mkdir -p / cp batches, "a; b; true".
                for (part in cmd.split("; ")) {
                    val pq = quoted(part)
                    when {
                        part.startsWith("mkdir -p -- ") -> pq.forEach { dirs += it }
                        part.startsWith("touch ") -> addFile(pq[0], 0)
                        part.startsWith("cp -- ") -> {
                            val (src, dst) = pq
                            val size = files[src]
                            if (size != null && src !in failCopy && dst.substringBeforeLast('/') in dirs) files[dst] = size
                        }
                    }
                }
                ShellResult(0, "")
            }
        }
    }
}

class SaveBackupTest {
    private val pkg = "com.example.game"
    private val app = "${FilePaths.ANDROID_DATA}/$pkg"
    private val saves = SaveRules.SAVES_DIR

    private fun backup(sh: FsShell, logged: MutableList<String> = mutableListOf()) =
        SaveBackup(sh, TestSupport.clock, ZoneOffset.UTC, random = { 0x1234L }, log = { _, _, d, _ -> logged += d })

    private fun gameFolder(sh: FsShell) {
        sh.dirs += app
        sh.addFile("$app/files/save1.dat", 1_000)
        sh.addFile("$app/files/profile/settings.json", 200)
        sh.addFile("$app/files/Logs/output.log", 5_000)
        sh.addFile("$app/cache/http/abc", 9_000)
        sh.addFile("$app/files/Unity/123/Analytics/values", 50)
        sh.addFile("$app/files/content/level.bundle", 3_000)
        sh.addFile("$app/files/big.dat", SaveRules.MAX_FILE_BYTES + 1)
    }

    @Test
    fun `skip rules leave out caches, logs, content and big files`() {
        assertFalse(SaveRules.skipped("files/save1.dat", 10))
        assertFalse(SaveRules.skipped("files/UE4Game/X/X/Saved/SaveGames/slot1.sav", 10))
        assertTrue(SaveRules.skipped("cache/x", 10))
        assertTrue(SaveRules.skipped("files/UE4Game/X/X/Saved/Logs/x.txt", 10))
        assertTrue(SaveRules.skipped("files/il2cpp/Metadata/x", 10))
        assertTrue(SaveRules.skipped("files/x.obb", 10))
        assertTrue(SaveRules.skipped("files/x.dat", SaveRules.MAX_FILE_BYTES + 1))
        assertTrue(SaveRules.skipped("files/.q2ipart-0123456789abcdef", 1))
    }

    @Test
    fun `plan keeps saves and counts what was skipped`() = runBlocking {
        val sh = FsShell().also(::gameFolder)
        val plan = backup(sh).scan(pkg)!!
        assertTrue(plan.folderFound)
        assertEquals(listOf("files/profile/settings.json", "files/save1.dat"), plan.files.map { it.rel })
        assertEquals(1_200L, plan.bytes)
        assertEquals(5, plan.skippedFiles)
    }

    @Test
    fun `no folder means no saves, not an error`() = runBlocking {
        val plan = backup(FsShell()).scan(pkg)!!
        assertFalse(plan.folderFound)
        assertFalse(plan.hasSaves)
    }

    @Test
    fun `scan without the connection is null`() = runBlocking {
        val sh = FsShell().also { it.connected = false }
        assertNull(backup(sh).scan(pkg))
    }

    @Test
    fun `listing parse drops foreign and malformed lines`() {
        val out = "${SaveRules.FOUND_MARK}\n10|$app/files/a\nstat: x: Permission denied\n5|/elsewhere/b\nabc|$app/files/c\n7|$app/files/d|e\n"
        val files = SaveRules.parseListing(app, out)
        assertEquals(listOf(SaveFile("files/a", 10), SaveFile("files/d|e", 7)), files)
    }

    @Test
    fun `folder name is readable and safe`() {
        val n = SaveRules.folderName("Beat Saber: Deluxe/Edition!", pkg, TestSupport.now, ZoneOffset.UTC)
        assertEquals("Beat Saber Deluxe Edition-$pkg-2026-11-18_12-00", n)
        assertTrue(FilePaths.isValidName(n))
        assertEquals("$pkg-2026-11-18_12-00", SaveRules.folderName("***", pkg, TestSupport.now, ZoneOffset.UTC))
    }

    @Test
    fun `copy commands stay under the length limit and create folders first`() {
        val files = (1..50).map { SaveFile("files/dir$it/file-with-a-long-name-$it.dat", 1) }
        val cmds = SaveRules.copyCommands(files, app, "$saves/x/data", maxChars = 600)
        assertTrue(cmds.size > 1)
        cmds.forEach { c ->
            assertTrue(c.length < 800)
            assertTrue(c.startsWith("mkdir -p -- "))
            assertTrue(c.endsWith("; true"))
        }
        assertEquals(50, cmds.sumOf { c -> c.split("; ").count { it.startsWith("cp -- ") } })
    }

    @Test
    fun `backup copies saves into a named folder with a manifest`() = runBlocking {
        val sh = FsShell().also(::gameFolder)
        val b = backup(sh)
        val r = b.backup("Example Game", b.scan(pkg)!!)
        assertEquals(SaveOutcome.DONE, r.outcome)
        assertEquals("$saves/Example Game-$pkg-2026-11-18_12-00", r.path)
        assertEquals(2, r.files)
        assertEquals(1_200L, r.bytes)
        assertEquals(1_000L, sh.files["${r.path}/data/files/save1.dat"])
        assertEquals(200L, sh.files["${r.path}/data/files/profile/settings.json"])
        assertNull(sh.files["${r.path}/data/cache/http/abc"])
        val m = SaveRules.parseManifest(sh.contents["${r.path}/${SaveRules.MANIFEST}"]!!)!!
        assertEquals(pkg, m.pkg)
        assertTrue(m.complete)
        assertEquals(SaveReason.uninstall, m.reason)
        assertTrue(sh.files.keys.none { Partials.isPartial(FilePaths.name(it.substringBeforeLast("/data"))) && "q2ipart" in it })
    }

    @Test
    fun `a second backup in the same minute gets its own name`() = runBlocking {
        val sh = FsShell().also(::gameFolder)
        val b = backup(sh)
        val plan = b.scan(pkg)!!
        val first = b.backup("Example Game", plan)
        val second = b.backup("Example Game", plan)
        assertEquals("${first.path} (1)", second.path)
    }

    @Test
    fun `not enough space fails before copying anything`() = runBlocking {
        val sh = FsShell().also(::gameFolder).also { it.freeBytes = 100_000_000 }
        val b = backup(sh)
        val r = b.backup("Example Game", b.scan(pkg)!!)
        assertEquals(SaveOutcome.FAILED, r.outcome)
        assertTrue(r.noSpace)
        assertTrue(sh.log.none { it.contains("cp -- ") })
    }

    @Test
    fun `some files failing gives a partial backup that says so`() = runBlocking {
        val sh = FsShell().also(::gameFolder)
        sh.failCopy += "$app/files/save1.dat"
        val logged = mutableListOf<String>()
        val b = backup(sh, logged)
        val r = b.backup("Example Game", b.scan(pkg)!!)
        assertEquals(SaveOutcome.PARTIAL, r.outcome)
        assertEquals(1, r.failedFiles)
        assertFalse(r.ok)
        val m = SaveRules.parseManifest(sh.contents["${r.path}/${SaveRules.MANIFEST}"]!!)!!
        assertFalse(m.complete)
        assertEquals(1, m.failed)
        assertTrue(logged.single().contains("couldn't be copied"))
    }

    @Test
    fun `nothing copied removes the partial folder`() = runBlocking {
        val sh = FsShell().also(::gameFolder)
        sh.failCopy += listOf("$app/files/save1.dat", "$app/files/profile/settings.json")
        val b = backup(sh)
        val r = b.backup("Example Game", b.scan(pkg)!!)
        assertEquals(SaveOutcome.FAILED, r.outcome)
        assertTrue(sh.dirs.none { "q2ipart" in it })
    }

    @Test
    fun `nothing to back up is not a failure`() = runBlocking {
        val r = backup(FsShell()).backup("X", SavePlan(pkg, folderFound = true))
        assertEquals(SaveOutcome.NOTHING, r.outcome)
        assertTrue(r.ok)
    }

    @Test
    fun `restore copies files back after stopping the game`() = runBlocking {
        val sh = FsShell().also(::gameFolder)
        val b = backup(sh)
        val made = b.backup("Example Game", b.scan(pkg)!!)
        sh.files["$app/files/save1.dat"] = 1L
        sh.files.remove("$app/files/profile/settings.json")
        val manifest = SaveRules.parseManifest(sh.contents["${made.path}/${SaveRules.MANIFEST}"]!!)!!
        val r = b.restore(SaveBackupEntry(made.path!!, manifest))
        assertEquals(SaveOutcome.DONE, r.outcome)
        assertEquals(1_000L, sh.files["$app/files/save1.dat"])
        assertEquals(200L, sh.files["$app/files/profile/settings.json"])
        assertTrue(sh.log.any { it == "am force-stop $pkg" })
    }

    @Test
    fun `restore needs the game to have run once`() = runBlocking {
        val sh = FsShell()
        val path = "$saves/X-$pkg-2026-11-18_12-00"
        sh.addFile("$path/data/files/save1.dat", 10)
        val r = backup(sh).restore(SaveBackupEntry(path, SaveManifest(pkg = pkg, label = "X", createdAt = "", files = 1, bytes = 10)))
        assertEquals(SaveOutcome.FAILED, r.outcome)
        assertTrue(r.needsFirstRun)
        assertTrue(sh.log.none { it.startsWith("am force-stop") })
    }

    @Test
    fun `restore refuses folders outside Saves and locked packages`() = runBlocking {
        val b = backup(FsShell())
        val m = SaveManifest(pkg = pkg, label = "X", createdAt = "", files = 1, bytes = 1)
        assertEquals(SaveOutcome.FAILED, b.restore(SaveBackupEntry("${FilePaths.DOWNLOAD}/x", m)).outcome)
        assertEquals(SaveOutcome.FAILED, b.restore(SaveBackupEntry("$saves/x", m.copy(pkg = "com.oculus.vrshell"))).outcome)
    }

    @Test
    fun `manifest parse rejects bad package names`() {
        val ok = SaveRules.encodeManifest(SaveManifest(pkg = pkg, label = "X", createdAt = "t", files = 1, bytes = 1))
        assertNotNull(SaveRules.parseManifest(ok))
        assertNull(SaveRules.parseManifest(ok.replace(pkg, "rm -rf")))
        assertNull(SaveRules.parseManifest("{"))
    }
}
