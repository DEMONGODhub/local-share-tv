package com.localshare.tv

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import com.localshare.tv.ui.FocusCard
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient

/** Plays every video or song in the folder as a playlist, resumes where you stopped, and streams over the phone's Wi-Fi. */
@Composable
fun PlayerScreen(api: Api?, media: Media, store: Store, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var title by remember { mutableStateOf(media.items[media.index].name) }
    var controls by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var index by remember { mutableIntStateOf(media.index) }
    var fit by remember { mutableIntStateOf(0) } // 0 fit, 3 fill, 4 zoom (PlayerView resize modes)
    var sleepMin by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var pv by remember { mutableStateOf<PlayerView?>(null) }
    val firstOption = remember { androidx.compose.ui.focus.FocusRequester() }

    val player = remember(media) {
        ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(api?.client ?: OkHttpClient())))
            .build().apply {
                val items = media.items.map {
                    val sub = media.subs[it.name.substringBeforeLast('.').lowercase()]
                    MediaItem.Builder().setUri(if (it.url.isNotEmpty()) it.url else api!!.fileUrl(it.path)).setMediaId(if (it.url.isNotEmpty()) "shared:${it.name}:${it.size}" else it.path)
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(it.name).build())
                        .setSubtitleConfigurations(
                            if (sub == null) emptyList() else listOf(
                                MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(sub))
                                    .setMimeType(if (sub.substringBefore('?').endsWith(".vtt", true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
                                    .setLanguage("und").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build(),
                            ),
                        ).build()
                }
                setMediaItems(items, media.index, store.position(items[media.index].mediaId))
                playWhenReady = true
                prepare()
            }
    }

    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                title = item?.mediaMetadata?.title?.toString() ?: title
                index = player.currentMediaItemIndex
                error = null
            }
            override fun onPlayerError(e: PlaybackException) {
                error = "This file can't be played on this TV"
                if (player.hasNextMediaItem()) { player.seekToNextMediaItem(); player.prepare() }
            }
        }
        player.addListener(l)
        onDispose {
            save(player, store)
            player.removeListener(l)
            player.release()
        }
    }
    LaunchedEffect(player) { while (true) { delay(5000); save(player, store) } }
    // sleep timer: pause and leave when the time is up
    LaunchedEffect(sleepMin) {
        if (sleepMin > 0) { delay(sleepMin * 60_000L); player.pause(); onClose() }
    }
    BackHandler(enabled = menu) { menu = false; pv?.requestFocus() }
    LaunchedEffect(menu) { if (menu) runCatching { firstOption.requestFocus() } }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { c ->
                PlayerView(c).apply {
                    this.player = player
                    useController = true
                    controllerShowTimeoutMs = 4000
                    setShowNextButton(true)
                    setShowPreviousButton(true)
                    setKeepContentOnPlayerReset(true)
                    isFocusable = true
                    setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> controls = v == View.VISIBLE })
                    // the remote's Menu or Info button opens the options
                    setOnKeyListener { _, code, ev ->
                        if (ev.action == android.view.KeyEvent.ACTION_DOWN && (code == android.view.KeyEvent.KEYCODE_MENU || code == android.view.KeyEvent.KEYCODE_INFO)) { menu = !menu; true } else false
                    }
                    pv = this
                    post { requestFocus() }
                }
            },
            update = { it.resizeMode = fit },
        )
        if (media.items[index.coerceIn(0, media.items.size - 1)].kind == "audio") {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("♪", fontSize = 120.sp, color = MaterialTheme.colorScheme.primary)
                Text(title, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 80.dp))
                Text("${index + 1} of ${media.items.size}", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (controls || error != null) {
            Box(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent))).padding(horizontal = 40.dp, vertical = 28.dp)) {
                Column {
                    Text(title, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    error?.let { Text(it, fontSize = 18.sp, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        if (controls && !menu) FocusCard({ menu = true }, Modifier.align(Alignment.TopEnd).padding(28.dp)) {
            Text("⚙ Options", Modifier.padding(horizontal = 22.dp, vertical = 12.dp), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
        }
        if (menu) Box(Modifier.fillMaxSize().background(Color(0xCC000000)), contentAlignment = Alignment.Center) {
            Column(Modifier.width(520.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Options", fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, color = MaterialTheme.colorScheme.primary)
                FocusCard({ fit = when (fit) { 0 -> 3; 3 -> 4; else -> 0 } }, Modifier.fillMaxWidth().focusRequester(firstOption)) {
                    Text("Picture: " + when (fit) { 3 -> "Stretch to fill"; 4 -> "Zoom to fill"; else -> "Fit the screen" } + "   (OK to change)", Modifier.padding(20.dp), fontSize = 20.sp, color = Color.White)
                }
                FocusCard({ sleepMin = when (sleepMin) { 0 -> 15; 15 -> 30; 30 -> 60; else -> 0 } }, Modifier.fillMaxWidth()) {
                    Text("Sleep timer: " + (if (sleepMin == 0) "Off" else "$sleepMin minutes") + "   (OK to change)", Modifier.padding(20.dp), fontSize = 20.sp, color = Color.White)
                }
                FocusCard({ menu = false; pv?.requestFocus() }, Modifier.fillMaxWidth()) {
                    Text("Back to the video", Modifier.padding(20.dp), fontSize = 20.sp, color = Color.White)
                }
                Text("Speed, audio language and subtitles are in the ⚙ button on the video bar.", fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text("Back: close · Left/Right: skip 10s · OK: pause · Menu: options", Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp), fontSize = 12.sp, color = Color(0x66FFFFFF))
    }
}

private fun save(p: Player, store: Store) {
    val id = p.currentMediaItem?.mediaId ?: return
    val d = p.duration
    store.setPosition(id, if (d > 0 && p.currentPosition > d * 0.95) 0 else p.currentPosition)
}
