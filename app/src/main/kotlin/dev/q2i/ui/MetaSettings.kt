package dev.q2i.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

/**
 * A page in Meta's own settings. [actions] are tried in order: Meta's own action first (found as intent filters of
 * com.oculus.panelapp.settings on v210), then Android's, which Meta relays to the same page.
 */
data class MetaShortcut(val title: String, val body: String, val actions: List<String>)

val META_SHORTCUTS = listOf(
    MetaShortcut(
        "Software update", "See the installed version and check for system updates.",
        listOf("com.oculus.action.SOFTWARE_UPDATE_SETTINGS", "android.settings.SYSTEM_UPDATE_SETTINGS"),
    ),
    MetaShortcut(
        "Storage", "Meta's view of free space and app sizes. Library > Files in Q2I shows more detail.",
        listOf("com.oculus.action.STORAGE_SETTINGS", "android.settings.INTERNAL_STORAGE_SETTINGS"),
    ),
    MetaShortcut(
        "Wi-Fi", "Join or forget networks. For Air Link and streaming, a 5 GHz network works best.",
        listOf("com.oculus.action.WIFI_SETTINGS", "android.settings.WIFI_SETTINGS"),
    ),
    MetaShortcut(
        "Bluetooth", "Pair headphones, keyboards and game controllers.",
        listOf("com.oculus.action.BLUETOOTH_SETTINGS", "android.settings.BLUETOOTH_SETTINGS"),
    ),
    MetaShortcut(
        "Quick settings", "Brightness, volume, Do not disturb and the other quick switches.",
        listOf("com.oculus.action.QUICK_SETTINGS"),
    ),
    MetaShortcut(
        "All settings", "Meta's full settings app.",
        listOf("com.oculus.action.SETTINGS", "android.settings.SETTINGS"),
    ),
)

/** Meta settings that have no direct link: where to find them by hand. */
private val HOW_TO = listOf(
    "Auto wake (the headset wakes when you put it on)" to "Settings > System > Power.",
    "Auto sleep (how long before the headset sleeps)" to "Settings > System > Power.",
    "Battery saver" to "Settings > System > Power.",
    "Switching between hands and controllers by itself" to "Settings > Movement tracking > Hand and body tracking.",
    "Refresh rate (72, 90 or 120 Hz)" to "Settings > System > Display. Q2I can also set it per game.",
)

private fun resolves(context: Context, action: String): Boolean =
    context.packageManager.resolveActivity(Intent(action), PackageManager.MATCH_DEFAULT_ONLY) != null

/**
 * Opens one page of Meta's Settings app by its route (for example "/power"), through Meta's settings action with the
 * route in the "uri" extra. Verified on v210: works whether Settings is closed or already open on another page.
 * False when Meta's Settings app isn't there or refused to start.
 */
fun openMetaSettingsPage(context: Context, route: String): Boolean {
    val intent = Intent("com.oculus.action.SETTINGS").putExtra("uri", route).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) == null) return false
    return runCatching { context.startActivity(intent) }.isSuccess
}

/** Opens the first of [actions] that starts; false when none did. */
fun openFirst(context: Context, actions: List<String>): Boolean =
    actions.any { a -> runCatching { context.startActivity(Intent(a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess }

/** Settings > Meta settings: shortcuts into Meta's settings pages. Pages this headset doesn't have are hidden. */
@Composable
fun MetaSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    // Up to 12 package-manager lookups: done on IO so opening the page never blocks a frame. null = still checking.
    val available by produceState<List<MetaShortcut>?>(null) {
        value = withContext(Dispatchers.IO) { META_SHORTCUTS.filter { s -> s.actions.any { resolves(context, it) } } }
    }
    var problem by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        ScreenTitle("Meta settings", "Shortcuts to the headset's own settings, for things Q2I doesn't change.") {
            SecondaryButton("Back to Settings", onClick = onBack)
        }
        problem?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution) }
        val shown = available
        if (shown == null) LoadingState("Looking for Meta's settings pages…")
        else if (shown.isEmpty()) {
            Text(
                "This headset doesn't offer any of these pages to other apps. Open Settings from the Meta menu instead.",
                style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
            )
        }
        shown?.forEach { s ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
                    Column(Modifier.weight(1f)) {
                        Text(s.title, style = MaterialTheme.typography.titleMedium)
                        Text(s.body, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                    }
                    SecondaryButton("Open") {
                        problem = if (openFirst(context, s.actions)) null
                        else "Meta's ${s.title} page didn't open. Open Settings from the Meta menu and find ${s.title} there."
                    }
                }
            }
        }
        SectionHeader("No direct link", "Meta doesn't let other apps open these. Here is where to find them.")
        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                HOW_TO.forEach { (what, where) ->
                    Column {
                        Text(what, style = MaterialTheme.typography.titleMedium)
                        Text(where, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                    }
                }
                Text(
                    "Menu names can change with Meta's updates.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
        }
        Gap(Space.xl)
    }
}
