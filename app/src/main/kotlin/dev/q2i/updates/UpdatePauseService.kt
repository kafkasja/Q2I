package dev.q2i.updates

import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import dev.q2i.core.Blackhole
import dev.q2i.core.BlackholeKind
import dev.q2i.core.PauseServiceState
import dev.q2i.core.PauseStatus
import dev.q2i.core.UpdateCommands
import java.io.FileDescriptor
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * The system update pause: a VPN that only applies to Meta's updater (`com.oculus.updater`). Every packet the
 * updater sends is answered with a failure ([Blackhole]): lookups get "no such name", connections get a reset.
 * No other app goes through it. Runs in its own small process (`:vpn`) and can start before the user unlocks.
 *
 * Fail-open: when this process dies, Android removes the VPN and updates are allowed again.
 * All starting and stopping happens on one background thread ([control]); packets are read on another.
 */
class UpdatePauseService : VpnService() {
    private val store by lazy { UpdatePause.serviceStore(this) }
    private val control: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "q2i-update-pause-control") }

    /** The running tunnel; null when stopped. Set to null first on a deliberate stop. */
    @Volatile private var tunnel: Tunnel? = null
    private val lookups = AtomicLong()
    private val resets = AtomicLong()
    @Volatile private var lastBlockedAt: String? = null
    @Volatile private var since: String? = null

    /** The newest start id received; stops use it so a start that arrived meanwhile is never dropped. */
    @Volatile private var lastStartId = 0

    private class Tunnel(val pfd: ParcelFileDescriptor, val wakeRead: FileDescriptor, val wakeWrite: FileDescriptor, val thread: Thread)

    override fun onCreate() {
        super.onCreate()
        alive = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        post { sync(startId) }
        // Sticky: if Android kills this process while the pause should run, it restarts the service and sync()
        // decides again from updates.json (and stops the service when nothing should be paused).
        return START_STICKY
    }

    override fun onRevoke() {
        post {
            stopTunnel(status(PauseServiceState.REVOKED, error = "Another VPN app took over, or the permission was removed"))
            stopSelfResult(lastStartId)
        }
    }

    override fun onDestroy() {
        control.execute { if (tunnel != null) stopTunnel(status(PauseServiceState.STOPPED)) }
        control.shutdown()
        alive = false
        super.onDestroy()
        // Nothing runs in this process any more: end it instead of leaving it cached (about 40 MB).
        UpdatePause.exitWhenIdle { control.isTerminated }
    }

    /**
     * Matches the tunnel to updates.json. Runs on [control]. Always writes a fresh status so callers can wait for it.
     * Stops only with [startId], so a newer start (queued behind this one) still gets its own sync.
     */
    private fun sync(startId: Int) {
        try {
            val config = store.readConfigOrNull()
            when {
                config == null -> {
                    stopTunnel(PauseStatus(PauseServiceState.ERROR, now(), error = "Update settings could not be read", at = now()))
                    stopSelfResult(startId)
                }
                // An Update now window that is over counts as paused, even before the main process records it.
                !PauseRules.shouldBlock(config, Instant.now(), Build.FINGERPRINT) -> {
                    stopTunnel(PauseStatus(PauseServiceState.STOPPED, now(), at = now()))
                    stopSelfResult(startId)
                }
                tunnel == null -> startTunnel(startId)
                else -> write(status(PauseServiceState.RUNNING))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Update pause sync failed", e)
            runCatching { write(status(PauseServiceState.ERROR, error = e.message ?: e::class.simpleName)) }
        }
    }

    private fun startTunnel(startId: Int) {
        if (prepare(this) != null) {
            write(PauseStatus(PauseServiceState.NEEDS_PERMISSION, now(), error = "Q2I needs your OK to pause updates", at = now()))
            stopSelfResult(startId)
            return
        }
        val refusal = updaterRefusal()
        if (refusal != null) {
            write(PauseStatus(PauseServiceState.ERROR, now(), error = refusal, at = now()))
            stopSelfResult(startId)
            return
        }
        val pfd = try {
            Builder()
                .setSession("Q2I update pause")
                .setMtu(MTU)
                .addAddress("10.111.222.1", 32)
                .addAddress("fd71:3221:9e7a::1", 128)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer("10.111.222.2")
                .addDnsServer("fd71:3221:9e7a::2")
                .addAllowedApplication(UpdateCommands.UPDATER)
                .setBlocking(false)
                .setMetered(false)
                .establish()
        } catch (e: Exception) { // NameNotFound, IllegalArgument, IllegalState, Security
            write(PauseStatus(PauseServiceState.ERROR, now(), error = "Could not start the pause: ${e.message}", at = now()))
            stopSelfResult(startId)
            return
        }
        if (pfd == null) {
            write(PauseStatus(PauseServiceState.NEEDS_PERMISSION, now(), error = "Q2I needs your OK to pause updates", at = now()))
            stopSelfResult(startId)
            return
        }
        val wake = try {
            Os.pipe()
        } catch (e: ErrnoException) {
            pfd.close()
            write(PauseStatus(PauseServiceState.ERROR, now(), error = "Could not start the pause: ${e.message}", at = now()))
            stopSelfResult(startId)
            return
        }
        since = now()
        lookups.set(0)
        resets.set(0)
        lastBlockedAt = null
        val thread = Thread({ loop(pfd.fileDescriptor, wake[0]) }, "q2i-update-pause")
        tunnel = Tunnel(pfd, wake[0], wake[1], thread)
        write(status(PauseServiceState.RUNNING))
        thread.start()
    }

    /** Null when Meta's updater may be put in the VPN; otherwise why not. Only its own, unshared app uid qualifies. */
    private fun updaterRefusal(): String? {
        val uid = try {
            packageManager.getPackageUid(UpdateCommands.UPDATER, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return "Meta's updater is not installed"
        }
        val owners = packageManager.getPackagesForUid(uid)?.toList()
        return if (uid >= Process.FIRST_APPLICATION_UID && owners == listOf(UpdateCommands.UPDATER)) null
        else "Meta's updater shares its identity with other apps; Q2I won't pause it"
    }

    /** Packet thread: waits for packets (or the wake pipe), answers each with a failure. */
    private fun loop(tun: FileDescriptor, wake: FileDescriptor) {
        val buf = ByteArray(MTU + 100)
        val fds = arrayOf(
            StructPollfd().apply { fd = tun; events = OsConstants.POLLIN.toShort() },
            StructPollfd().apply { fd = wake; events = OsConstants.POLLIN.toShort() },
        )
        var dirty = false
        var lastFlush = SystemClock.elapsedRealtime()
        try {
            while (true) {
                fds.forEach { it.revents = 0 }
                val wait = if (dirty) (lastFlush + FLUSH_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0).toInt() else -1
                try {
                    Os.poll(fds, wait)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    throw IOException(e)
                }
                if (fds[1].revents.toInt() != 0) return // deliberate stop
                val r = fds[0].revents.toInt()
                if (r and (OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL) != 0) throw IOException("The tunnel closed")
                if (r and OsConstants.POLLIN != 0) {
                    while (true) {
                        val n = try {
                            Os.read(tun, buf, 0, buf.size)
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) break
                            throw IOException(e)
                        }
                        if (n <= 0) break
                        val reply = Blackhole.respond(buf, n) ?: continue
                        try {
                            Os.write(tun, reply.packet, 0, reply.packet.size)
                        } catch (e: ErrnoException) {
                            if (e.errno != OsConstants.EAGAIN) throw IOException(e)
                            continue // tunnel queue full: drop the reply; the updater times out instead
                        }
                        when (reply.kind) {
                            BlackholeKind.DNS_NXDOMAIN -> lookups.incrementAndGet()
                            BlackholeKind.TCP_RESET -> resets.incrementAndGet()
                        }
                        lastBlockedAt = now()
                        dirty = true
                    }
                }
                if (dirty && SystemClock.elapsedRealtime() - lastFlush >= FLUSH_MS) {
                    write(status(PauseServiceState.RUNNING))
                    lastFlush = SystemClock.elapsedRealtime()
                    dirty = false
                }
            }
        } catch (e: IOException) {
            if (tunnel != null) { // not a deliberate stop
                Log.e(TAG, "Update pause stopped", e)
                post {
                    stopTunnel(status(PauseServiceState.ERROR, error = "The pause stopped: ${e.message}"))
                    stopSelfResult(lastStartId)
                }
            }
        }
    }

    /** Stops the tunnel (if any), then writes [final]. Runs on [control]. */
    private fun stopTunnel(final: PauseStatus?) {
        val t = tunnel
        tunnel = null // marks the stop as deliberate for the packet thread
        if (t != null) {
            runCatching { Os.write(t.wakeWrite, byteArrayOf(1), 0, 1) }
            runCatching { t.thread.join(1_000) }
            runCatching { t.pfd.close() } // closing the last reference removes the VPN
            runCatching { Os.close(t.wakeWrite) }
            runCatching { Os.close(t.wakeRead) }
        }
        if (final != null) write(final)
    }

    /** Runs [block] on [control]; after onDestroy (executor shut down) there is nothing left to do. */
    private fun post(block: () -> Unit) {
        try {
            control.execute(block)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "Update pause service already stopped", e)
        }
    }

    private fun status(state: PauseServiceState, error: String? = null) =
        PauseStatus(state, since, lookups.get(), resets.get(), lastBlockedAt, error, at = now())

    private fun write(s: PauseStatus) {
        try {
            store.writeStatus(s)
        } catch (e: Exception) {
            Log.e(TAG, "Could not write the update pause status", e)
        }
    }

    private fun now(): String = Instant.now().toString()

    companion object {
        /** True between onCreate and onDestroy (this process only). */
        @Volatile
        var alive = false
            private set

        private const val TAG = "Q2I"

        private const val MTU = 1500
        /** How often the counters reach the status file while packets arrive. */
        private const val FLUSH_MS = 10_000L
    }
}
