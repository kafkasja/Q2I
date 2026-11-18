package dev.q2i

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import dev.q2i.bridge.AdbKeys
import dev.q2i.bridge.Bridge
import dev.q2i.core.Catalog
import dev.q2i.core.DebloatEngine
import dev.q2i.core.InsightsEngine
import dev.q2i.core.StateStore
import dev.q2i.data.DeviceRepository
import java.io.File
import java.time.Clock

class Q2IApp : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}

val Context.container: AppContainer get() = (applicationContext as Q2IApp).container

/** Wires core to the Android world. One instance per process. */
class AppContainer(context: Context) {
    val clock: Clock = Clock.systemUTC()
    val osBuild: String = Build.DISPLAY
    val vrosBuild: Int? = systemProperty("ro.vros.build.version")?.toIntOrNull()

    /** state/ in the app's external files dir so PC scripts can read it over adb. */
    val store = StateStore(File(context.getExternalFilesDir(null) ?: context.filesDir, "state"))

    val catalogs: List<Catalog> = loadCatalogs(context)
    val catalog: Catalog? = Catalog.select(catalogs, Build.DEVICE, osBuild, vrosBuild)

    val bridge = Bridge(context, AdbKeys(File(context.filesDir, "adb")))
    val engine = DebloatEngine(bridge, catalog, store, osBuild, clock)
    val insights = InsightsEngine(clock)
    val device = DeviceRepository(context, clock)
    val prefs = context.getSharedPreferences("q2i", Context.MODE_PRIVATE)

    var autoReapply: Boolean
        get() = prefs.getBoolean("autoReapply", true)
        set(v) = prefs.edit().putBoolean("autoReapply", v).apply()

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
