package com.localshare.tv

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject

/** What the phone says about its stream: "h264" (smooth), "mjpeg" (old), "starting" or "none". */
data class StreamInfo(val codec: String = "none", val w: Int = 0, val h: Int = 0, val kbps: Int = 0, val fps: Int = 0, val note: String = "")

fun Api.streamInfo(q: Int): StreamInfo = try {
    client.newCall(Request.Builder().url("$base/api/screen/stat?q=$q").build()).execute().use { r ->
        if (!r.isSuccessful) StreamInfo() else JSONObject(r.body?.string() ?: "{}").let {
            StreamInfo(it.optString("codec", "none"), it.optInt("w"), it.optInt("h"), it.optInt("kbps"), it.optInt("fps"), it.optString("note"))
        }
    }
} catch (e: Exception) { StreamInfo() }

/** Chooses the smooth stream when the phone offers it and the old one otherwise, and follows the phone if it switches. */
@Composable
fun ScreenScreen(api: Api, onClose: () -> Unit) {
    var codec by remember { mutableStateOf("starting") }
    LaunchedEffect(api) {
        withContext(Dispatchers.IO) {
            while (isActive) {
                val c = api.streamInfo(0).codec
                if (c == "h264" || c == "mjpeg" || c == "none") { if (c != codec) codec = c }
                delay(3000)
            }
        }
    }
    when (codec) {
        "h264" -> H264Screen(api, onClose)
        "mjpeg" -> MjpegScreen(api, onClose)
        else -> Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text(if (codec == "none") "Nobody is sharing a screen right now" else "Connecting to the phone's screen…", fontSize = 24.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val QUALITY = listOf("Auto", "480p", "720p", "1080p")

/** The phone's screen as smooth video with its sound. Up and Down change the quality; the phone makes one stream, so the highest request wins. */
@OptIn(UnstableApi::class)
@Composable
fun H264Screen(api: Api, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var q by remember { mutableIntStateOf(0) }
    var info by remember { mutableStateOf(StreamInfo(codec = "h264")) }
    var secs by remember { mutableIntStateOf(0) }
    var showHelp by remember { mutableStateOf(true) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    LaunchedEffect(Unit) { while (true) { delay(1000); secs++ } }
    LaunchedEffect(Unit) { delay(6000); showHelp = false }

    // the phone turns or changes size: its video response ends, and we simply ask again
    val player = remember(api) {
        val src = { ProgressiveMediaSource.Factory(OkHttpDataSource.Factory(api.client), androidx.media3.extractor.ExtractorsFactory { arrayOf<androidx.media3.extractor.Extractor>(FragmentedMp4Extractor()) }).createMediaSource(MediaItem.fromUri("${api.base}/api/screen-video")) }
        ExoPlayer.Builder(ctx)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(2000, 15000, 250, 500).build())
            .build().apply {
                setMediaSource(src()); playWhenReady = true; prepare()
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) { setMediaSource(src()); prepare() } }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) { postRetry(this@apply, src) }
                })
            }
    }
    DisposableEffect(player) { onDispose { player.release() } }

    // the phone's sound is a separate raw stream
    LaunchedEffect(api) {
        withContext(Dispatchers.IO) {
            while (isActive) {
                var track: AudioTrack? = null
                try {
                    val call = api.client.newCall(Request.Builder().url("${api.base}/api/screen-audio").build())
                    kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
                    call.execute().use { r ->
                        if (!r.isSuccessful) return@use
                        val rate = r.header("X-Rate")?.toIntOrNull() ?: 24000
                        val ch = if ((r.header("X-Channels")?.toIntOrNull() ?: 2) == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                        val min = AudioTrack.getMinBufferSize(rate, ch, AudioFormat.ENCODING_PCM_16BIT)
                        track = AudioTrack(AudioManager.STREAM_MUSIC, rate, ch, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 2), AudioTrack.MODE_STREAM).also { it.play() }
                        val src = r.body!!.source()
                        val buf = ByteArray(4096)
                        while (isActive) { val n = src.read(buf); if (n < 0) break; track?.write(buf, 0, n) }
                    }
                } catch (e: Exception) {
                } finally { try { track?.stop(); track?.release() } catch (e: Exception) { } }
                delay(2000)
            }
        }
    }

    // tell the phone what quality this TV wants and show what it is making
    LaunchedEffect(api, q) {
        withContext(Dispatchers.IO) { while (isActive) { info = api.streamInfo(q); delay(2000) } }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black).focusRequester(focus)
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (e.key.nativeKeyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> { q = (q + 1) % 4; showHelp = true; true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { q = (q + 3) % 4; showHelp = true; true }
                    else -> false
                }
            }.focusable(),
    ) {
        AndroidView({ c -> PlayerView(c).apply { useController = false; this.player = player; keepScreenOn = true; setShutterBackgroundColor(android.graphics.Color.BLACK) } }, Modifier.fillMaxSize())
        Text(
            "● LIVE  ${secs / 60}:${"%02d".format(secs % 60)}  ·  ${if (info.w > 0) "${minOf(info.w, info.h)}p" else "…"}  ·  ${info.fps} fps  ·  ${"%.1f".format(info.kbps / 1000.0)} Mbps  ·  Quality: ${QUALITY[q]}${if (info.note.isNotEmpty()) "  ·  ${info.note}" else ""}",
            Modifier.align(Alignment.TopStart).padding(24.dp).background(Color(0xB30C0C0D), MaterialTheme.shapes.extraLarge).padding(horizontal = 18.dp, vertical = 8.dp),
            fontSize = 16.sp, color = MaterialTheme.colorScheme.primary,
        )
        if (showHelp) Text("Up / Down: quality · Back: close", Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp), fontSize = 13.sp, color = Color(0x80FFFFFF))
    }
}

@OptIn(UnstableApi::class)
private fun postRetry(p: ExoPlayer, src: () -> androidx.media3.exoplayer.source.MediaSource) {
    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ try { p.setMediaSource(src()); p.prepare() } catch (e: Exception) { } }, 1500)
}
