package dev.q2i

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.StrictMode
import android.util.Log
import dev.q2i.bridge.AdbKeys
import dev.q2i.bridge.Bridge
import dev.q2i.core.Catalog
import dev.q2i.core.DebloatEngine
import dev.q2i.core.InsightsEngine
import dev.q2i.core.NotificationControl
import dev.q2i.core.ShellStore
import dev.q2i.core.StateStore
import dev.q2i.core.HealthStore
import dev.q2i.core.OptimizationEngine
import dev.q2i.core.PerfEngine
import dev.q2i.core.SampleReason
import dev.q2i.core.UpdateControl
import dev.q2i.core.UpdateStore
import dev.q2i.updates.UpdatePause
import dev.q2i.health.AppDumpReader
import dev.q2i.health.BatterySampler
import dev.q2i.health.BridgeReader
import dev.q2i.health.ChainedReader
import dev.q2i.health.HealthRepository
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import dev.q2i.core.CleanLaunchEngine
import dev.q2i.core.LibraryStore
import dev.q2i.data.DeviceRepository
import dev.q2i.data.LibraryRepository
import dev.q2i.launch.GameLauncher
import dev.q2i.launch.GameSessions
import java.io.File
import dev.q2i.core.FilePaths
import dev.q2i.core.TrashStore
import dev.q2i.files.ApkReader
import dev.q2i.files.FileRepository
import dev.q2i.files.Thumbnails
import java.time.Clock

class Q2IApp : Application() {
    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        // The update-pause process only runs the VPN service and its starter: no container, sampler or receivers.
        if (Application.getProcessName().endsWith(UpdatePause.VPN_PROCESS_SUFFIX)) return
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // Debug builds log disk access on the main thread (tag StrictMode).
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().penaltyLog().build())
        }
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // Builds the container (catalog parse, state migration) off the main thread while the
        // activity starts; the first main-thread access then finds it ready or waits less.
        io.launch { container }
        // Battery history: periodic job (as set in Settings), a sample now, and level/plug changes while the process lives.
        io.launch {
            BatterySampler.schedule(this@Q2IApp)
            BatterySampler.record(this@Q2IApp, SampleReason.APP_START)
        }
        // Wireless debugging "Only when needed": an open Q2I screen counts as using the connection.
        registerActivityLifecycleCallbacks(dev.q2i.footprint.WirelessKeeper.UiTracker(this))

        ContextCompat.registerReceiver(
            this, BatterySampler.LiveReceiver(), IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_EXPORTED,
        )
    }
}

val Context.container: AppContainer get() = (applicationContext as Q2IApp).container

/** Wires core to the Android world. One instance per process. */
class AppContainer(context: Context) {
    val clock: Clock = Clock.systemUTC()
    val osBuild: String = Build.DISPLAY
    val vrosBuild: Int? = systemProperty("ro.vros.build.version")?.toIntOrNull()

    /**
     * App-private state/ is the copy Q2I reads and trusts. Every write is mirrored to state/ in the
     * external files dir, where the PC scripts read it over adb (other tools can write there too,
     * so it is never read back). Older versions kept the only copy there: it is moved in once.
     */
    val store: StateStore = run {
        val shared = context.getExternalFilesDir(null)?.let { File(it, "state") }
        StateStore(File(context.filesDir, "state"), shared).apply {
            if (shared != null) {
                runCatching { migrateFrom(shared) }
                    .onSuccess { if (it.isNotEmpty()) Log.i("Q2I", "Moved state files to private storage: $it") }
                    .onFailure { Log.e("Q2I", "Could not move state files to private storage", it) }
            }
        }
    }

    val catalogs: List<Catalog> = loadCatalogs(context)
    val catalog: Catalog? = Catalog.select(catalogs, Build.DEVICE, osBuild, vrosBuild)

    val bridge = Bridge(context, AdbKeys(File(context.filesDir, "adb")))
    val engine = DebloatEngine(bridge, catalog, store, osBuild, clock, isUserApp = { isUserApp(context, it) })
    val insights = InsightsEngine(clock)
    val device = DeviceRepository(context, clock)
    val prefs = context.getSharedPreferences("q2i", Context.MODE_PRIVATE)

    // Health: diagnostics, battery history and measured optimizations.
    val health = HealthStore(store.dir, context.getExternalFilesDir(null)?.let { File(it, "state") })
    val diagnostics = ChainedReader(listOf(AppDumpReader(), BridgeReader(bridge)))
    val perf = PerfEngine(bridge, store, health, clock)
    /** Recording quality (Files → Captures); its props sit in applied.json next to the performance props. */
    val captureQuality = dev.q2i.core.CaptureQualityEngine(bridge, store, clock)
    val optimizer = OptimizationEngine(bridge, engine, health, perf, clock)
    val healthRepo = HealthRepository(context, diagnostics, bridge, health, catalog, engine, clock)

    // Library: launching games with their own settings, clean launch and the session watcher.
    val library = LibraryStore(store.dir)
    val libraryRepo = LibraryRepository(context, clock)
    val sessions = GameSessions()
    val cleanLaunch = CleanLaunchEngine(bridge, store, clock)
    val launcher = GameLauncher(
        context.applicationContext, bridge, perf, cleanLaunch, diagnostics, library, libraryRepo, sessions, health, store, catalog,
        { isUserApp(context, it) }, clock,
    )

    // Files: shared storage directly, Android/data|obb through the bridge.
    val trash = TrashStore(File(FilePaths.TRASH_DIR))
    val files = FileRepository(context.applicationContext, bridge, store, trash, clock)
    val apks = ApkReader(context.applicationContext)
    val thumbnails = Thumbnails(context.applicationContext, apks)

    /** Uninstalling your own apps (full uninstall, then the folders the OS left) and finding what they left in shared storage. */
    val uninstaller = dev.q2i.core.Uninstaller(bridge) { kind, pkg, detail, ok -> engine.log(kind, pkg, detail, dev.q2i.core.LogBy.user, ok) }
    val leftoverFinder = dev.q2i.data.LeftoverFinder(context.applicationContext)

    /** Game save backups in Q2I/Saves, made before an uninstall and put back from Files > Saved games. */
    val saves = dev.q2i.core.SaveBackup(
        bridge, clock, log = { kind, pkg, detail, ok -> engine.log(kind, pkg, detail, dev.q2i.core.LogBy.user, ok) },
    ) { cmd, timeout -> bridge.run(cmd, timeout) }

    /** Private DNS filters (Settings > Internet); dns.json sits with the other state files and is mirrored for the PC script. */
    val privateDns = dev.q2i.core.PrivateDnsControl(
        dev.q2i.net.AndroidGlobalSettings(context.applicationContext, bridge), dev.q2i.net.AndroidDnsProbe(),
        store.dir, store.log, clock, store.mirrorDir,
    )

    // Update control: updates.json lives in device-protected storage (read before unlock), mirrored like the other state files.
    val updateStore = UpdateStore(UpdatePause.dir(context), context.getExternalFilesDir(null)?.let { File(it, "state") })
    val updates = UpdateControl(bridge, updateStore, engine, health, clock)

    /** Shell mode: shell.json (private, not mirrored; the PC script switches Shell mode off through its component). */
    val shell = ShellStore(store.dir, clock)

    /** Per-app notification blocking; notifications.json sits with the other state files and is mirrored the same way. */
    val notifications = NotificationControl(bridge, store.dir, store.log, clock, store.mirrorDir)

    /** The first-run question "Pause system updates?" was answered (or onboarding covered it). */
    var updatesAsked: Boolean
        get() = prefs.getBoolean("updatesAsked", false)
        set(v) = prefs.edit().putBoolean("updatesAsked", v).apply()

    /** Show experimental optimizations (off by default). */
    var showExperimental: Boolean
        get() = prefs.getBoolean("showExperimental", false)
        set(v) = prefs.edit().putBoolean("showExperimental", v).apply()

    var autoReapply: Boolean
        get() = prefs.getBoolean("autoReapply", true)
        set(v) = prefs.edit().putBoolean("autoReapply", v).apply()

    /** After a restart, switch wireless debugging back on so Q2I reconnects without a PC. */
    var autoReconnect: Boolean
        get() = prefs.getBoolean("autoReconnect", true)
        set(v) = prefs.edit().putBoolean("autoReconnect", v).apply()

    /** A third-party app: installed and not part of the system image. Unknown packages are not. */
    private fun isUserApp(context: Context, pkg: String): Boolean = try {
        (context.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM) == 0
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun loadCatalogs(context: Context): List<Catalog> {
        val names = context.assets.list("catalog").orEmpty().filter { it.endsWith(".json") }
        return names.mapNotNull { name ->
            runCatching { Catalog.parse(context.assets.open("catalog/$name").bufferedReader().readText()) }
                .onFailure { Log.e("Q2I", "Bad catalog $name", it) }
                .getOrNull()
        }
    }

    private fun systemProperty(key: String): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as String
    }.getOrNull()?.takeIf { it.isNotBlank() }
}
