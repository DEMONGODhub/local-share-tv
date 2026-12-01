package com.localshare.tv

import android.graphics.BitmapFactory
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Request

/** The old picture-by-picture stream (JPEG). OK zooms in steps, the arrows move around when zoomed. */
@Composable
fun MjpegScreen(api: Api, onClose: () -> Unit) {
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    var status by remember { mutableStateOf("Connecting to the phone's screen…") }
    var fps by remember { mutableIntStateOf(0) }
    var secs by remember { mutableIntStateOf(0) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var px by remember { mutableFloatStateOf(0f) }
    var py by remember { mutableFloatStateOf(0f) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    LaunchedEffect(Unit) { while (true) { delay(1000); secs++ } }

    LaunchedEffect(api) {
        withContext(Dispatchers.IO) {
            val call = api.client.newCall(Request.Builder().url("${api.base}/api/screen").build())
            try {
                kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
                call.execute().use { r ->
                    if (!r.isSuccessful) { status = "Nobody is sharing a screen right now"; return@use }
                    val src = r.body!!.source()
                    var count = 0
                    var t0 = System.currentTimeMillis()
                    while (isActive) {
                        var len = -1
                        while (true) { // part headers, ended by an empty line
                            val line = src.readUtf8LineStrict()
                            if (line.isEmpty()) { if (len >= 0) break else continue }
                            if (line.startsWith("Content-Length:", ignoreCase = true)) len = line.substringAfter(':').trim().toInt()
                        }
                        val bytes = src.readByteArray(len.toLong())
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { frame = it.asImageBitmap() }
                        count++
                        val now = System.currentTimeMillis()
                        if (now - t0 >= 1000) { fps = count; count = 0; t0 = now }
                    }
                }
            } catch (e: Exception) {
                if (isActive) status = "The phone stopped sharing its screen"
            }
        }
    }

    fun clamp() {
        val mx = (zoom - 1f) * size.width / 2f
        val my = (zoom - 1f) * size.height / 2f
        px = px.coerceIn(-mx, mx)
        py = py.coerceIn(-my, my)
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black).onSizeChanged { size = it }.focusRequester(focus)
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                val step = 140f
                when (e.key.nativeKeyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        zoom = when { zoom < 1.4f -> 1.5f; zoom < 1.9f -> 2f; zoom < 2.9f -> 3f; else -> 1f }
                        if (zoom == 1f) { px = 0f; py = 0f }
                        clamp(); true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (zoom > 1f) { px += step; clamp(); true } else false
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (zoom > 1f) { px -= step; clamp(); true } else false
                    KeyEvent.KEYCODE_DPAD_UP -> if (zoom > 1f) { py += step; clamp(); true } else false
                    KeyEvent.KEYCODE_DPAD_DOWN -> if (zoom > 1f) { py -= step; clamp(); true } else false
                    else -> false
                }
            }.focusable().clipToBounds(),
    ) {
        val f = frame
        if (f != null) {
            Image(f, "The phone's screen", Modifier.fillMaxSize().graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = px; translationY = py }, contentScale = ContentScale.Fit)
        } else {
            Text(status, Modifier.align(Alignment.Center), fontSize = 24.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val quality = if (f == null) "" else "  ·  ${f.width}×${f.height}  ·  ${fps} fps"
        Text(
            "● LIVE  ${secs / 60}:${"%02d".format(secs % 60)}$quality${if (zoom > 1f) "  ·  ${(zoom * 100).toInt()}%" else ""}",
            Modifier.align(Alignment.TopStart).padding(24.dp).background(Color(0xB30C0C0D), MaterialTheme.shapes.extraLarge).padding(horizontal = 18.dp, vertical = 8.dp),
            fontSize = 16.sp, color = MaterialTheme.colorScheme.primary,
        )
        Text("OK: zoom · Arrows: move when zoomed · Back: close", Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp), fontSize = 13.sp, color = Color(0x80FFFFFF))
    }
}
