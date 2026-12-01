package com.localshare.tv

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localshare.tv.ui.TvTheme

class MainActivity : ComponentActivity() {
    private val vm: TvViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { val st by vm.state.collectAsStateWithLifecycle(); TvTheme(androidx.compose.ui.graphics.Color(st.accent)) { App(vm) } }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { vm.remote.collect { (k, t) -> press(k, t) } } }
    }

    private fun key(code: Int) {
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** A button pressed on a guest's phone. Keys act inside LocalShare TV; volume and Home are the TV's own. */
    private fun press(k: String, t: String) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (k) {
            "up" -> key(KeyEvent.KEYCODE_DPAD_UP)
            "down" -> key(KeyEvent.KEYCODE_DPAD_DOWN)
            "left" -> key(KeyEvent.KEYCODE_DPAD_LEFT)
            "right" -> key(KeyEvent.KEYCODE_DPAD_RIGHT)
            "ok" -> key(KeyEvent.KEYCODE_DPAD_CENTER)
            "playpause" -> key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "del" -> key(KeyEvent.KEYCODE_DEL)
            "back" -> vm.back() // does nothing on the first screen, so a guest cannot close the app
            "home" -> startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "volup" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "voldown" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
            "text" -> KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(t.take(80).toCharArray())?.forEach { dispatchKeyEvent(it) }
        }
    }
}

@Composable
private fun App(vm: TvViewModel) {
    val st by vm.state.collectAsStateWithLifecycle()
    val api = vm.api
    BackHandler(enabled = st.web != null || st.screen || st.pdf != null || st.video != null || st.photos != null || st.phone != null || st.relay || st.asking != null) { vm.back() }
    val hs by vm.host.state.collectAsStateWithLifecycle()
    hs.offers.firstOrNull()?.let { o ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { vm.host.answer(o.id, false) },
            title = { androidx.compose.material3.Text("${o.from} wants to send ${o.count} ${if (o.count == 1) "file" else "files"}") },
            text = { androidx.compose.material3.Text("${android.text.format.Formatter.formatShortFileSize(androidx.compose.ui.platform.LocalContext.current, o.bytes)}. Saved in the first folder you share.") },
            confirmButton = { androidx.compose.material3.TextButton({ vm.host.answer(o.id, true) }) { androidx.compose.material3.Text("Accept") } },
            dismissButton = { androidx.compose.material3.TextButton({ vm.host.answer(o.id, false) }) { androidx.compose.material3.Text("Decline") } },
        )
    }
    val v = st.video
    val ph = st.photos
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        when {
            st.web != null -> WebScreen(st.web!!) { vm.back() }
            st.screen && api != null -> ScreenScreen(api) { vm.back() }
            st.pdf != null -> PdfScreen(api, st.pdf!!) { vm.back() }
            st.video != null -> PlayerScreen(api, st.video!!, vm.store) { vm.back() }
            st.photos != null -> PhotoScreen(api, st.photos!!)
            st.relay || (api != null && st.phone != null) -> BrowseScreen(st, api, vm)
            else -> Shell(st, vm)
        }
    }
}
