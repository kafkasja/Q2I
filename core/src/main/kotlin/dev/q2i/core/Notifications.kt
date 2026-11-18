package dev.q2i.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Clock

/**
 * Per-app notification blocking. On Android 13 and later an app may only post notifications while it holds the
 * POST_NOTIFICATIONS runtime permission (apps targeting older versions get it added by the system). `cmd notification`
 * has no per-app switch, and the POST_NOTIFICATION app op only mirrors the permission, so Q2I revokes the permission
 * and marks it user-fixed so the app can't ask again. Undo puts back exactly the grant and flags it had before.
 */
object NotificationCommands {
    const val PERMISSION = "android.permission.POST_NOTIFICATIONS"

    /** Ends every read, so an empty answer (permission not requested) is told apart from a lost connection. */
    const val END = "@@Q2I@@END"

    /** The flags `pm set-permission-flags` accepts, keyed by how `dumpsys package` prints them. */
    val SETTABLE = linkedMapOf(
        "USER_SET" to "user-set",
        "USER_FIXED" to "user-fixed",
        "REVIEW_REQUIRED" to "review-required",
        "REVOKED_COMPAT" to "revoked-compat",
        "REVOKE_WHEN_REQUESTED" to "revoke-when-requested",
    )

    /** The flags Q2I sets when it blocks: the user decided, and the app can't ask again. */
    val BLOCK_FLAGS = listOf("USER_SET", "USER_FIXED")

    fun read(pkg: String) =
        "dumpsys package ${Commands.requireValid(pkg)} | grep '$PERMISSION: granted='; echo '$END'"

    fun block(pkg: String): String {
        val p = Commands.requireValid(pkg)
        return Commands.allOf(
            listOf(
                "pm revoke --user 0 $p $PERMISSION",
                "pm set-permission-flags --user 0 $p $PERMISSION ${BLOCK_FLAGS.joinToString(" ") { pmFlag(it) }}",
            ),
        )
    }

    /** Back to [original]: Q2I's flags cleared, the grant put back, then the original settable flags set again. */
    fun restore(pkg: String, original: NotificationOriginal): String {
        val p = Commands.requireValid(pkg)
        val flags = original.flags.filter { it in SETTABLE }
        return Commands.allOf(
            listOfNotNull(
                "pm clear-permission-flags --user 0 $p $PERMISSION ${BLOCK_FLAGS.joinToString(" ") { pmFlag(it) }}",
                if (original.granted) "pm grant --user 0 $p $PERMISSION" else "pm revoke --user 0 $p $PERMISSION",
                flags.takeIf { it.isNotEmpty() }?.let { f -> "pm set-permission-flags --user 0 $p $PERMISSION ${f.joinToString(" ") { pmFlag(it) }}" },
            ),
        )
    }

    private fun pmFlag(dumpName: String): String = requireNotNull(SETTABLE[dumpName]) { "Unknown permission flag: $dumpName" }

    private val line = Regex("""android\.permission\.POST_NOTIFICATIONS: granted=(true|false)(?:, flags=\[([^\]]*)\])?""")

    /**
     * Output of [read] → the permission as it is now. Null when the output is not a complete answer (no end marker:
     * the command didn't run to the end). No permission line = the app never asked for notifications.
     */
    fun parse(stdout: String): NotificationPermission? {
        if (!stdout.contains(END)) return null
        val m = line.find(stdout) ?: return NotificationPermission(declared = false, granted = false, flags = emptySet())
        val flags = m.groupValues[2].split('|').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return NotificationPermission(declared = true, granted = m.groupValues[1] == "true", flags = flags)
    }
}

/** POST_NOTIFICATIONS for one app, as `dumpsys package` lists it for user 0. */
data class NotificationPermission(val declared: Boolean, val granted: Boolean, val flags: Set<String>) {
    /** REVOKED_COMPAT: an old app whose grant is switched off for compatibility; it can't post either. */
    val allowed: Boolean get() = declared && granted && "REVOKED_COMPAT" !in flags

    /** The system or a device policy holds the grant; `pm revoke` is refused. */
    val fixed: Boolean get() = "SYSTEM_FIXED" in flags || "POLICY_FIXED" in flags

    fun original() = NotificationOriginal(granted, flags.filter { it in NotificationCommands.SETTABLE }.sorted())
}

/** What Q2I puts back: the grant and the flags `pm set-permission-flags` can set. */
@Serializable
data class NotificationOriginal(val granted: Boolean, val flags: List<String> = emptyList())

@Serializable
data class NotificationBlock(val original: NotificationOriginal, val at: String)

/** notifications.json: apps whose notifications Q2I blocked. Written before the change, removed after the undo. */
@Serializable
data class NotificationsFile(val schema: Int = 1, val blocked: Map<String, NotificationBlock> = emptyMap())

enum class NotificationState {
    ALLOWED,
    /** Blocked by Q2I (undo puts back the original). */
    BLOCKED_BY_Q2I,
    /** Blocked by the user in the headset's settings, or never allowed. */
    BLOCKED,
    /** The app never asks to show notifications. */
    NOT_USED,
    /** The system keeps notifications on for this app. */
    FIXED,
}

data class NotificationStatus(val state: NotificationState, val mayChange: Boolean)

data class NotificationResult(val ok: Boolean, val message: String, val status: NotificationStatus? = null)

object NotificationPolicy {
    /** Third-party apps and Meta apps that the protection rules don't keep untouched. Q2I itself never. */
    fun mayBlock(pkg: String, entry: CatalogEntry?, isUserApp: Boolean): Boolean {
        if (!Commands.isValidPackage(pkg) || Protection.isHardProtected(pkg)) return false
        if (isUserApp) return true
        return DebloatEngine.isMetaPackage(pkg) && !Protection.isProtected(pkg, entry)
    }
}

class NotificationControl(
    private val shell: Shell,
    private val dir: File,
    private val log: ActionLog?,
    private val clock: Clock,
    /** The PC-readable copy; never read back. */
    private val mirrorDir: File? = null,
) {
    private val file = File(dir, FILE)
    private val lock = Mutex()

    /** Throws [StateFileDamaged] when the file and its backup are both unreadable. */
    fun read(): NotificationsFile = when (val r = readStored(file, NotificationsFile.serializer())) {
        Stored.Missing -> NotificationsFile()
        is Stored.Good -> r.value
        Stored.Damaged -> throw StateFileDamaged(file)
    }

    fun blockedPackages(): Set<String> = runCatching { read().blocked.keys }.getOrDefault(emptySet())

    /** Null when the headset can't be asked right now. */
    suspend fun status(pkg: String, mayBlock: Boolean): NotificationStatus? {
        val p = readPermission(pkg) ?: return null
        return statusOf(pkg, p, mayBlock)
    }

    private fun statusOf(pkg: String, p: NotificationPermission, mayBlock: Boolean): NotificationStatus {
        val byQ2I = pkg in blockedPackages()
        return when {
            !p.declared -> NotificationStatus(NotificationState.NOT_USED, false)
            p.fixed -> NotificationStatus(NotificationState.FIXED, false)
            p.allowed -> NotificationStatus(NotificationState.ALLOWED, mayBlock)
            byQ2I -> NotificationStatus(NotificationState.BLOCKED_BY_Q2I, true)
            else -> NotificationStatus(NotificationState.BLOCKED, false)
        }
    }

    /** Blocks [pkg]'s notifications. Refuses protected packages before anything reaches the shell. */
    suspend fun block(pkg: String, entry: CatalogEntry?, isUserApp: Boolean): NotificationResult = lock.withLock {
        guard {
            if (!NotificationPolicy.mayBlock(pkg, entry, isUserApp)) {
                return@guard NotificationResult(false, "Q2I leaves this app's notifications alone: the headset needs it.")
            }
            val before = readPermission(pkg) ?: return@guard NotificationResult(false, "Q2I can't reach the headset right now.")
            when {
                !before.declared -> return@guard NotificationResult(false, "This app doesn't show notifications.", statusOf(pkg, before, true))
                before.fixed -> return@guard NotificationResult(false, "The headset keeps notifications on for this app.", statusOf(pkg, before, true))
                !before.allowed -> return@guard NotificationResult(true, "Notifications are already blocked.", statusOf(pkg, before, true))
            }
            // Journal first, so a crash or a lost connection mid-way can still be undone.
            val cfg = read()
            write(cfg.copy(blocked = cfg.blocked + (pkg to NotificationBlock(before.original(), clock.instant().toString()))))
            val r = run(NotificationCommands.block(pkg))
            val after = readPermission(pkg)
            if (after != null && !after.allowed) {
                log(pkg, "Notifications blocked", true)
                NotificationResult(true, "Notifications blocked", statusOf(pkg, after, true))
            } else {
                // Nothing changed: there is nothing to put back.
                if (after != null && after.allowed) write(read().let { it.copy(blocked = it.blocked - pkg) })
                val why = r?.message?.ifBlank { null } ?: "no connection"
                log(pkg, "Notifications: couldn't block ($why)", false)
                NotificationResult(false, "Q2I couldn't block the notifications ($why)", after?.let { statusOf(pkg, it, true) })
            }
        }
    }

    /** Puts back what [pkg] had before Q2I blocked it. Works for protected packages too (undo is always possible). */
    suspend fun restore(pkg: String): NotificationResult = lock.withLock { guard { restoreLocked(pkg) } }

    /** Undo for every app Q2I blocked. */
    suspend fun restoreAll(): List<NotificationResult> = lock.withLock {
        val pkgs = runCatching { read().blocked.keys.toList() }.getOrElse { return@withLock listOf(NotificationResult(false, it.message ?: "notifications.json is damaged")) }
        pkgs.map { guard { restoreLocked(it) } }
    }

    private suspend fun restoreLocked(pkg: String): NotificationResult {
        val entry = read().blocked[pkg] ?: return NotificationResult(true, "Nothing to undo")
        val original = entry.original
        val r = run(NotificationCommands.restore(pkg, original))
        val after = readPermission(pkg)
        val matches = after != null && after.granted == original.granted &&
            after.flags.filter { it in NotificationCommands.SETTABLE }.toSet() == original.flags.toSet()
        // The app was uninstalled: nothing is left to put back.
        val gone = after != null && !after.declared
        return if (matches || gone) {
            write(read().let { it.copy(blocked = it.blocked - pkg) })
            log(pkg, if (gone) "Notifications: app no longer installed, nothing to put back" else "Notifications back to how they were", true)
            NotificationResult(true, "Notifications are back to how they were", after?.let { statusOf(pkg, it, true) })
        } else {
            val why = r?.message?.ifBlank { null } ?: if (after == null) "no connection" else "the headset kept a different setting"
            log(pkg, "Notifications: couldn't put them back ($why)", false)
            NotificationResult(false, "Q2I couldn't put the notifications back ($why)", after?.let { statusOf(pkg, it, true) })
        }
    }

    private suspend fun readPermission(pkg: String): NotificationPermission? =
        run(NotificationCommands.read(pkg))?.let { NotificationCommands.parse(it.stdout) }

    private suspend fun run(cmd: String): ShellResult? = try {
        shell.run(cmd)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun write(c: NotificationsFile) {
        val text = Json.encodeToString(NotificationsFile.serializer(), c)
        writeStored(dir, file, text, NotificationsFile.serializer())
        mirrorDir?.let { m -> runCatching { writeAtomically(m, File(m, FILE), text) } }
    }

    private fun log(pkg: String, detail: String, ok: Boolean) {
        runCatching { log?.append(LogEntry(clock.instant().toString(), LogKind.info, pkg, detail, LogBy.user, ok)) }
    }

    private suspend fun guard(block: suspend () -> NotificationResult): NotificationResult = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NotificationResult(false, "Notifications: ${e.message ?: e::class.simpleName}")
    }

    companion object {
        const val FILE = "notifications.json"
    }
}
