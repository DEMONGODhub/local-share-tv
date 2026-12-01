package com.localshare.tv

import android.graphics.Bitmap
import android.graphics.Color as AColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * PDFs on the TV. Left/Right turn pages (or move sideways once zoomed in), OK zooms in steps,
 * Up/Down move vertically when zoomed. Pages are drawn by Android's own PDF renderer.
 */
@Composable
fun PdfScreen(api: Api?, e: Entry, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val focus = remember { FocusRequester() }
    val lock = remember { Mutex() }
    var renderer by remember { mutableStateOf<PdfRenderer?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pages by remember { mutableIntStateOf(0) }
    var page by remember { mutableIntStateOf(0) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var px by remember { mutableFloatStateOf(0f) }
    var py by remember { mutableFloatStateOf(0f) }
    var bmp by remember { mutableStateOf<ImageBitmap?>(null) }
    var view by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    LaunchedEffect(e) {
        withContext(Dispatchers.IO) {
            try {
                val url = if (e.url.isNotEmpty()) e.url else api!!.fileUrl(e.path)
                val f = File(ctx.cacheDir, "tv-view.pdf")
                (api?.client ?: OkHttpClient()).newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw java.io.IOException("download")
                    f.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
                }
                val pr = PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY))
                pages = pr.pageCount
                renderer = pr
            } catch (ex: Exception) {
                error = "This PDF can't be opened on the TV"
            }
        }
    }
    DisposableEffect(Unit) { onDispose { try { renderer?.close() } catch (ex: Exception) { } } }

    // draw the current page, sized to fit the screen and then enlarged by the zoom
    LaunchedEffect(renderer, page, zoom, view) {
        val pr = renderer ?: return@LaunchedEffect
        if (view.width == 0 || view.height == 0) return@LaunchedEffect
        val made = withContext(Dispatchers.Default) {
            lock.withLock {
                val p = pr.openPage(page)
                try {
                    val fit = minOf(view.width.toFloat() / p.width, view.height.toFloat() / p.height) * zoom
                    var w = (p.width * fit).toInt().coerceAtLeast(64)
                    var h = (p.height * fit).toInt().coerceAtLeast(64)
                    val big = maxOf(w, h)
                    if (big > 3200) { w = w * 3200 / big; h = h * 3200 / big }
                    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    b.eraseColor(AColor.WHITE)
                    p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    b
                } finally {
                    p.close()
                }
            }
        }
        bmp = made.asImageBitmap()
    }

    fun maxX() = maxOf(0f, ((bmp?.width ?: 0) - view.width) / 2f)
    fun maxY() = maxOf(0f, ((bmp?.height ?: 0) - view.height) / 2f)
    fun turn(d: Int) {
        val n = (page + d).coerceIn(0, maxOf(0, pages - 1))
        if (n != page) { page = n; px = 0f; py = 0f }
    }

    Box(
        Modifier.fillMaxSize().background(Color(0xFF111113)).onSizeChanged { view = it }.focusRequester(focus).clipToBounds()
            .onKeyEvent { k ->
                if (k.type != KeyEventType.KeyDown) return@onKeyEvent false
                val step = 160f
                when (k.key.nativeKeyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        zoom = when { zoom < 1.4f -> 1.5f; zoom < 1.9f -> 2f; zoom < 2.9f -> 3f; else -> 1f }
                        px = 0f; py = 0f; true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { if (zoom > 1f && -px < maxX()) px = (px - step).coerceAtLeast(-maxX()) else turn(1); true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { if (zoom > 1f && px < maxX()) px = (px + step).coerceAtMost(maxX()) else turn(-1); true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { if (zoom > 1f && -py < maxY()) py = (py - step).coerceAtLeast(-maxY()) else turn(1); true }
                    KeyEvent.KEYCODE_DPAD_UP -> { if (zoom > 1f && py < maxY()) py = (py + step).coerceAtMost(maxY()) else turn(-1); true }
                    KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> { turn(1); true }
                    KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { turn(-1); true }
                    else -> false
                }
            }.focusable(),
    ) {
        val b = bmp
        when {
            error != null -> Text(error!!, Modifier.align(Alignment.Center), fontSize = 24.sp, color = MaterialTheme.colorScheme.error)
            b == null -> Text("Opening ${e.name}…", Modifier.align(Alignment.Center), fontSize = 24.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> Image(b, e.name, Modifier.fillMaxSize().graphicsLayer { translationX = px; translationY = py }, contentScale = ContentScale.None, alignment = Alignment.Center)
        }
        if (pages > 0) Text(
            "${e.name}   ·   Page ${page + 1} of $pages${if (zoom > 1f) "   ·   ${(zoom * 100).toInt()}%" else ""}",
            Modifier.align(Alignment.BottomStart).padding(20.dp).background(Color(0xB30C0C0D), MaterialTheme.shapes.extraLarge).padding(horizontal = 18.dp, vertical = 8.dp),
            fontSize = 16.sp, color = MaterialTheme.colorScheme.primary,
        )
        Text("Left/Right: page · OK: zoom · Arrows move when zoomed · Back: close", Modifier.align(Alignment.BottomEnd).padding(20.dp), fontSize = 13.sp, color = Color(0x80FFFFFF))
    }
}
