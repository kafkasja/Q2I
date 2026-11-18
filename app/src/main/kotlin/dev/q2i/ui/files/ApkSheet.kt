package dev.q2i.ui.files

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.q2i.container
import dev.q2i.core.ApkInstall
import dev.q2i.core.formatBytes
import dev.q2i.files.ApkInfo
import dev.q2i.ui.Banner
import dev.q2i.ui.LoadingState
import dev.q2i.ui.PrimaryButton
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.QuietButton
import dev.q2i.ui.Section
import dev.q2i.ui.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** KFM's APK sheet: what the app is, how it compares with the installed one, its game files, then Install. */
@Composable
fun ApkSheet(d: FilesDialog.Apk, bridge: Boolean, vm: FilesViewModel) {
    val info = (d.info as? Section.Ready)?.value
    AlertDialog(
        onDismissRequest = vm::dismissDialog,
        containerColor = Q2IColors.surfaceRaised,
        modifier = Modifier.widthIn(max = 760.dp),
        title = { Text(info?.label ?: dev.q2i.core.FilePaths.name(d.path), style = MaterialTheme.typography.titleLarge) },
        text = {
            when (val s = d.info) {
                Section.Loading -> LoadingState("Reading the app installer…")
                is Section.Failed -> Text(s.message, style = MaterialTheme.typography.bodyLarge)
                is Section.Unavailable -> Text(s.reason, style = MaterialTheme.typography.bodyLarge)
                is Section.Ready -> ApkBody(s.value, bridge)
            }
        },
        confirmButton = {
            if (info != null && ApkInstall.mayInstall(info.pkg)) {
                PrimaryButton(if (bridge) "Install" else "Install with Android's installer") { vm.install(info) }
            }
        },
        dismissButton = { QuietButton(if (info == null) "Close" else "Cancel", onClick = vm::dismissDialog) },
    )
}

@Composable
private fun ApkBody(a: ApkInfo, bridge: Boolean) {
    val context = LocalContext.current
    val icon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, a.path) {
        value = withContext(Dispatchers.IO) { context.container.apks.icon(a.path, 128)?.asImageBitmap() }
    }
    Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
            icon?.let { Image(it, null, Modifier.size(64.dp)) }
                ?: Box(Modifier.size(64.dp).background(Q2IColors.surface, RoundedCornerShape(14.dp)))
            Column {
                Text("Version ${a.versionName ?: "?"} (${a.versionCode}), ${formatBytes(a.bytes)}", style = MaterialTheme.typography.bodyLarge)
                Text(a.pkg, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
            }
        }
        Text(status(a), style = MaterialTheme.typography.bodyLarge)
        if (!ApkInstall.mayInstall(a.pkg)) {
            Banner(Icons.Filled.Warning, "Q2I can't install this app.", Q2IColors.caution)
        }
        if (a.sameSigner == false) {
            Banner(
                Icons.Filled.Warning,
                "Signed by someone else than the installed version: Android will refuse it unless you uninstall first.",
                Q2IColors.caution,
            )
        }
        if (a.obb.isNotEmpty()) {
            val n = a.obb.size
            Text(
                "$n game file${if (n == 1) "" else "s"} will be copied: ${formatBytes(a.obbBytes)}" +
                    if (bridge) "" else ". Game files (.obb) need Q2I's connection and won't be copied.",
                style = MaterialTheme.typography.bodyLarge,
                color = if (bridge) Q2IColors.text else Q2IColors.caution,
            )
            a.obb.forEach { Text("${it.name} · ${formatBytes(it.bytes)}", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim) }
        } else if (!bridge) {
            Text("Without Q2I's connection Android's own installer opens; it asks you to confirm.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        if (a.isInstalled) {
            Text("To go back afterwards, uninstall it from Library or Optimize > Each app. Android can't install an older version over a newer one.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        Text("Only install apps from people you trust.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
    }
}

private fun status(a: ApkInfo): String = when {
    !a.isInstalled -> "New app"
    a.isUpdate -> "Update from ${a.installedVersionName ?: a.installedVersionCode} to ${a.versionName ?: a.versionCode}"
    a.isSameVersion -> "Same version as installed"
    else -> "Older than the installed ${a.installedVersionName ?: a.installedVersionCode}: Android refuses to replace a newer version. " +
        "Uninstall the game first; back up its saves before that."
}
