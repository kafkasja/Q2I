package dev.q2i.ui.files

import android.graphics.BitmapFactory
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.q2i.core.FileEntry
import dev.q2i.core.FilePaths
import dev.q2i.core.formatBytes
import dev.q2i.ui.LoadingState
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Q2IType
import dev.q2i.ui.QuietButton
import dev.q2i.ui.SecondaryButton
import dev.q2i.ui.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Full-panel viewer over the list; Back closes it and the list keeps its scroll and selection. */
@Composable
fun ViewerOverlay(v: ViewerTarget, s: FilesUiState, vm: FilesViewModel) {
    Column(Modifier.fillMaxSize().background(Q2IColors.bg)) {
        val path = when (v) {
            is ViewerTarget.Image -> v.paths[v.index]
            is ViewerTarget.Video -> v.path
            is ViewerTarget.Text -> v.path
        }
        Row(Modifier.fillMaxWidth().padding(bottom = Space.m), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            SecondaryButton("Back", onClick = vm::closeViewer)
            Text(FilePaths.name(path), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.weight(1f))
            val entry = remember(path) { File(path).let { FileEntry(path, false, it.length(), it.lastModified() / 1000) } }
            QuietButton("Details") { vm.details(entry) }
            if (FilePaths.mayModify(path)) {
                QuietButton("Move to trash", color = Q2IColors.danger) { vm.closeViewer(); vm.askTrash(listOf(path)) }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (v) {
                is ViewerTarget.Image -> ImageViewer(v, vm)
                is ViewerTarget.Video -> VideoViewer(v.file)
                is ViewerTarget.Text -> TextViewer(v.file)
            }
        }
    }
}

private data class Decoded(val bitmap: ImageBitmap, val width: Int, val height: Int)

@Composable
private fun ImageViewer(v: ViewerTarget.Image, vm: FilesViewModel) {
    val file = v.files.getOrElse(v.index) { v.paths[v.index] }
    val decoded by produceState<Decoded?>(null, file) { value = withContext(Dispatchers.IO) { decode(file) } }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ vm.showViewer(v.copy(index = v.index - 1)) }, enabled = v.index > 0) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous picture", tint = if (v.index > 0) Q2IColors.text else Q2IColors.outline)
            }
            Box(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.Center) {
                val d = decoded
                if (d == null) LoadingState("Opening…") else Image(d.bitmap, FilePaths.name(file), Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            IconButton({ vm.showViewer(v.copy(index = v.index + 1)) }, enabled = v.index < v.paths.lastIndex) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next picture", tint = if (v.index < v.paths.lastIndex) Q2IColors.text else Q2IColors.outline)
            }
        }
        val f = File(file)
        Text(
            listOfNotNull(
                decoded?.let { "${it.width}×${it.height}" },
                formatBytes(f.length()),
                shortDate(f.lastModified() / 1000),
                if (v.paths.size > 1) "${v.index + 1} of ${v.paths.size}" else null,
            ).joinToString(" · "),
            style = Q2IType.numberSmall, color = Q2IColors.textDim, modifier = Modifier.padding(start = Space.l),
        )
    }
}

/** Decodes with inSampleSize so the long side is at most 2048 px. */
private fun decode(path: String): Decoded? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
    val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    return Decoded(bmp.asImageBitmap(), bounds.outWidth, bounds.outHeight)
}

@Composable
private fun VideoViewer(file: String) {
    AndroidView(
        factory = { ctx ->
            VideoView(ctx).apply {
                setVideoPath(file)
                setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                setOnPreparedListener { start() }
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { it.stopPlayback() },
    )
}

private sealed interface TextContent {
    data class Shown(val text: String, val truncated: Boolean) : TextContent
    data object NotText : TextContent
    data class Error(val message: String) : TextContent
}

/** First 1 MiB; UTF-8 (BOM aware) else Latin-1; more than 10 % control bytes in the first 4 KiB = not text. */
private fun readText(path: String): TextContent = try {
    val f = File(path)
    val limit = 1 shl 20
    val bytes = f.inputStream().use { input ->
        val buf = ByteArray(minOf(f.length(), limit.toLong()).toInt())
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        buf.copyOf(n)
    }
    val head = bytes.take(4096)
    val control = head.count { b -> val c = b.toInt() and 0xff; c < 0x20 && c != 9 && c != 10 && c != 13 && c != 12 }
    if (head.isNotEmpty() && control * 10 > head.size) {
        TextContent.NotText
    } else {
        val start = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
        val body = bytes.copyOfRange(start, bytes.size)
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(body)).toString()
        } catch (_: CharacterCodingException) {
            // A UTF-8 character cut at the 1 MiB limit is not a reason to fall back.
            if (f.length() > limit) String(body, Charsets.UTF_8) else String(body, Charsets.ISO_8859_1)
        }
        TextContent.Shown(text, f.length() > limit)
    }
} catch (e: java.io.IOException) {
    TextContent.Error(e.message ?: "Could not read the file")
}

@Composable
private fun TextViewer(file: String) {
    val content by produceState<TextContent?>(null, file) { value = withContext(Dispatchers.IO) { readText(file) } }
    when (val c = content) {
        null -> LoadingState("Opening…")
        TextContent.NotText -> Text("This file isn't text.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
        is TextContent.Error -> Text("Q2I couldn't read this file: ${c.message}", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution)
        is TextContent.Shown -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            if (c.truncated) Text("Showing the first 1 MB", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution)
            SelectionContainer(
                Modifier.weight(1f).fillMaxWidth().background(Q2IColors.surface, RoundedCornerShape(14.dp))
                    .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(Space.l),
            ) {
                Text(c.text, style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 16.sp, lineHeight = 22.sp), color = Q2IColors.text)
            }
        }
    }
}
