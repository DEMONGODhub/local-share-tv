package com.localshare.tv

import android.os.Environment
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localshare.tv.ui.FocusCard
import com.localshare.tv.ui.LogoMark
import com.localshare.tv.ui.QrCode
import java.io.File
import java.text.DateFormat
import java.util.Date

private val TABS = listOf("Share", "Devices", "Game", "Activity", "Settings", "Watch")

/** The same five sections as the phone app, in a menu on the left, plus Watch for the phone screens. */
@Composable
fun Shell(st: UiState, vm: TvViewModel) {
    val hs by vm.host.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Row(Modifier.fillMaxSize()) {
        Column(
            Modifier.width(250.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surface).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(44.dp).background(MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium), contentAlignment = Alignment.Center) {
                    LogoMark(30.dp, MaterialTheme.colorScheme.onPrimary, hs.running)
                }
                Text("LocalShare", fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
            }
            TABS.forEachIndexed { i, name ->
                val badge = if (i == 1) hs.waiting.size + hs.offers.size else 0
                FocusCard({ tab = i }, Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            name, Modifier.weight(1f), fontSize = 22.sp,
                            fontWeight = if (tab == i) FontWeight.ExtraBold else FontWeight.Normal,
                            color = if (tab == i) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                        if (badge > 0) Text("$badge", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            when (tab) {
                0 -> ShareTab(vm)
                1 -> DevicesTab(vm)
                2 -> GameTab(vm)
                3 -> ActivityTab(vm)
                4 -> SettingsTab(st, vm)
                else -> HomeScreen(st, vm)
            }
        }
    }
}

@Composable
private fun Title(t: String, sub: String = "") {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(t, fontSize = 38.sp, fontWeight = FontWeight.ExtraBold, color = MaterialTheme.colorScheme.primary)
        if (sub.isNotEmpty()) Text(sub, fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Line(text: String, sub: String = "", action: String = "") {
    Row(Modifier.padding(horizontal = 22.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            if (sub.isNotEmpty()) Text(sub, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        }
        if (action.isNotEmpty()) Text(action, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    }
}

// ---------- Share ----------

private fun roots(): List<File> = buildList {
    add(Environment.getExternalStorageDirectory())
    File("/storage").listFiles()?.filter { it.isDirectory && it.name != "self" && it.name != "emulated" && it.canRead() }?.let { addAll(it) }
}

@Composable
private fun ShareTab(vm: TvViewModel) {
    val h by vm.host.state.collectAsStateWithLifecycle()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val band = remember(h.url) { wifiBand(ctx) }
    var picking by remember { mutableStateOf(false) }
    var dir by remember { mutableStateOf<File?>(null) }
    Row(Modifier.fillMaxSize().padding(40.dp), horizontalArrangement = Arrangement.spacedBy(44.dp)) {
        Column(Modifier.width(330.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Title("Share", "Scan with a phone to see the folders on this TV")
            if (h.running) {
                QrCode(h.url, 300.dp, "QR code. Scan it with a phone camera to open the folders shared from this TV.")
                if (h.nameUrl.isNotEmpty()) Text(h.nameUrl.removePrefix("http://"), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text(h.url.removePrefix("http://"), fontSize = if (h.nameUrl.isEmpty()) 26.sp else 18.sp, fontWeight = FontWeight.Bold, color = if (h.nameUrl.isEmpty()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                if (band.isNotEmpty()) Text("Wi-Fi: $band", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (band.startsWith("2.4")) Text("This TV is on 2.4 GHz Wi-Fi, which is slower. Use 5 GHz or a cable for faster transfers.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (h.pin.isNotEmpty()) Text("Password: ${h.pin}", fontSize = 24.sp, color = MaterialTheme.colorScheme.primary)
                if (h.nameUrl.isNotEmpty()) Text("If the name does not open on a phone, use the numbers.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(h.error ?: "Starting…", fontSize = 20.sp, color = if (h.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                FocusCard({ vm.host.start(vm.localIpOrNull()) }, Modifier.fillMaxWidth()) { Line("Start sharing", "", "Start") }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (picking) {
                val d = dir
                Text(d?.path ?: "Choose where the folder is", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (d != null) {
                        item { FocusCard({ vm.host.addFolder(d.path); picking = false }, Modifier.fillMaxWidth()) { Line("Share this folder", d.path, "OK") } }
                        item { FocusCard({ dir = if (roots().any { it == d }) null else d.parentFile }, Modifier.fillMaxWidth()) { Line("..  Up") } }
                    }
                    val list = if (d == null) roots() else d.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.name.lowercase() } ?: emptyList()
                    items(list, key = { it.path }) { f -> FocusCard({ dir = f }, Modifier.fillMaxWidth()) { Line(if (d == null) f.path else f.name, "", "Open") } }
                    if (d != null && d.listFiles() == null) item { Text("No access to this folder. Allow All files for LocalShare TV in the TV's app settings.", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    item { FocusCard({ picking = false }, Modifier.fillMaxWidth()) { Line("Cancel") } }
                }
            } else {
                Text("Shared folders", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (h.folders.isEmpty()) item { Text("No folder yet. Phones can still chat and play games. Add a folder to share files.", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    items(h.folders, key = { it }) { f -> FocusCard({ vm.host.removeFolder(f) }, Modifier.fillMaxWidth()) { Line(File(f).name.ifEmpty { f }, f, "Remove") } }
                    item { FocusCard({ dir = null; picking = true }, Modifier.fillMaxWidth()) { Line("+ Add a folder", "", "Pick") } }
                    if (h.running) item { FocusCard({ vm.openHostWeb("") }, Modifier.fillMaxWidth()) { Line("Open the page on this TV", "Chat, games and your files", "Open") } }
                }
            }
        }
    }
}

// ---------- Devices ----------

private val PERMS = listOf(
    Triple(16, "Upload files", "Add files to your folders"),
    Triple(1, "Delete", "Delete files and folders"),
    Triple(2, "Rename", "Rename files and folders"),
    Triple(32, "Move", "Move files and folders"),
    Triple(4, "Edit text files", "Change text files"),
    Triple(8, "Game only", "Play the game but never see files"),
)

@Composable
private fun DevicesTab(vm: TvViewModel) {
    val h by vm.host.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(40.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Title("Devices", if (h.devices.isEmpty()) "Nobody is connected yet" else "${h.devices.size} connected") }
        if (h.waiting.isNotEmpty()) item { Text("Waiting to join", fontSize = 22.sp, fontWeight = FontWeight.SemiBold) }
        items(h.waiting, key = { "w" + it.id }) { d ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FocusCard({ vm.host.approve(d.id, true) }, Modifier.weight(1f)) { Line(d.name, d.ip, "Allow") }
                FocusCard({ vm.host.approve(d.id, false) }, Modifier.width(180.dp)) { Line("Deny") }
            }
        }
        items(h.devices, key = { it.id }) { d -> FocusCard({ open = d.id }, Modifier.fillMaxWidth()) { Line(d.name, d.ip, "Manage") } }
        if (h.blocks.isNotEmpty()) item { Text("Blocked", fontSize = 22.sp, fontWeight = FontWeight.SemiBold) }
        items(h.blocks, key = { "b" + it.id }) { b -> FocusCard({ vm.host.unblock(b.id) }, Modifier.fillMaxWidth()) { Line(b.name, b.ip, "Unblock") } }
    }
    val d = h.devices.firstOrNull { it.id == open }
    if (d != null) AlertDialog(
        onDismissRequest = { open = null },
        title = { Text(d.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PERMS.forEach { (bit, name, sub) ->
                    val on = d.perms and bit != 0
                    FocusCard({ vm.host.setPerms(d.id, if (on) d.perms and bit.inv() else d.perms or bit) }, Modifier.fillMaxWidth()) { Line(name, sub, if (on) "ON" else "OFF") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FocusCard({ vm.host.kick(d.id); open = null }, Modifier.weight(1f)) { Line("Disconnect") }
                    FocusCard({ vm.host.block(d.id); open = null }, Modifier.weight(1f)) { Line("Block") }
                }
            }
        },
        confirmButton = { TextButton({ open = null }) { Text("Done") } },
    )
}

// ---------- Game ----------

/** id, name, has a single-player version (false = needs two or more players). */
private val HUB_GAMES = listOf(
    Triple("hexgl", "HexGL Race", true), Triple("racer", "Retro Racer", true), Triple("plat3d", "Platformer 3D", true),
    Triple("chess", "Chess", false), Triple("ttt", "Tic-Tac-Toe", false), Triple("snake", "Snake Battle", false), Triple("draw", "Draw & Guess", false),
)

@Composable
private fun GameTab(vm: TvViewModel) {
    val h by vm.host.state.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(40.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Title("Game", "Orb Arena and the Arcade. D-pad or a gamepad to play. OK shoots.") }
        item { FocusCard({ vm.host.setGameEnabled(!h.gameEnabled) }, Modifier.fillMaxWidth()) { Line("Game for everyone", "Let connected devices play too", if (h.gameEnabled) "ON" else "OFF") } }
        item { FocusCard({ vm.openHostWeb("play") }, Modifier.fillMaxWidth()) { Line("Play Orb Arena", "${h.devices.size} other ${if (h.devices.size == 1) "player" else "players"} connected", "Play") } }
        item { FocusCard({ vm.openHostWeb("obs") }, Modifier.fillMaxWidth()) { Line("Watch the arena", "Spectate without playing", "Watch") } }
        item { FocusCard({ vm.openHostWeb("") }, Modifier.fillMaxWidth()) { Line("Arcade and chat", "Party games and the chat room", "Open") } }
        item { Text("Games library: choose what guests can open", fontSize = 22.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, modifier = Modifier.padding(top = 12.dp)) }
        HUB_GAMES.forEach { (id, name, canSolo) ->
            val on = !(",${h.gamesOff},").contains(",$id,")
            val multi = !(",${h.gamesSolo},").contains(",$id,")
            item(key = "g$id") { FocusCard({ vm.host.setHubGame(id, !on, multi) }, Modifier.fillMaxWidth()) { Line(name, if (on) "Visible to guests" else "Hidden from guests", if (on) "ON" else "OFF") } }
            if (on && canSolo) item(key = "m$id") { FocusCard({ vm.host.setHubGame(id, on, !multi) }, Modifier.fillMaxWidth()) { Line("$name: online multiplayer", if (multi) "Guests play together in a room" else "Single-player only", if (multi) "ON" else "OFF") } }
        }
        if (!h.running) item { Text("Start sharing in the Share tab first.", fontSize = 18.sp, color = MaterialTheme.colorScheme.error) }
    }
}

// ---------- Activity ----------

@Composable
private fun ActivityTab(vm: TvViewModel) {
    val h by vm.host.state.collectAsStateWithLifecycle()
    val df = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(40.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Title("Activity", if (h.running) "${h.devices.size} connected · ${h.folders.size} ${if (h.folders.size == 1) "folder" else "folders"} shared" else "Not sharing") }
        if (h.log.isEmpty()) item { Text("Nothing has happened yet.", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        items(h.log, key = { "${it.time}${it.who}${it.kind}${it.detail}" }) { l ->
            FocusCard({}, Modifier.fillMaxWidth()) { Line("${l.who} · ${l.kind}", "${df.format(Date(l.time))}  ${l.detail}") }
        }
    }
}

// ---------- Settings ----------

private val COLOURS = listOf(0xFFFFD60A, 0xFFFF6B6B, 0xFF4DD0E1, 0xFF7CFC7C, 0xFFB388FF, 0xFFFF9F1C).map { it.toInt() }

@Composable
private fun SettingsTab(st: UiState, vm: TvViewModel) {
    val h by vm.host.state.collectAsStateWithLifecycle()
    var rename by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(40.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Title("Settings") }
        item { FocusCard({ rename = true }, Modifier.fillMaxWidth()) { Line("Name guests see", h.hostName, "Change") } }
        item { FocusCard({ vm.host.togglePin() }, Modifier.fillMaxWidth()) { Line("Password", "A new 4-digit code each time sharing starts", if (h.usePin) "ON" else "OFF") } }
        item { FocusCard({ vm.host.setAskToJoin(!h.askToJoin) }, Modifier.fillMaxWidth()) { Line("Ask before a device joins", "You allow or deny each one in Devices", if (h.askToJoin) "ON" else "OFF") } }
        item { FocusCard({ vm.host.setAllowUploads(!h.allowUploads) }, Modifier.fillMaxWidth()) { Line("Let guests upload", "", if (h.allowUploads) "ON" else "OFF") } }
        item { FocusCard({ vm.host.setAllowDelete(!h.allowDelete) }, Modifier.fillMaxWidth()) { Line("Let guests delete", "", if (h.allowDelete) "ON" else "OFF") } }
        item { FocusCard({ vm.host.toggleGameOnly() }, Modifier.fillMaxWidth()) { Line("Game only", "Share no files, only games and chat", if (h.gameOnly) "ON" else "OFF") } }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                FocusCard({ vm.host.setMaxClients(h.maxClients - 1) }, Modifier.width(90.dp)) { Line("−") }
                Text("Up to ${h.maxClients} devices at once", Modifier.weight(1f), fontSize = 22.sp)
                FocusCard({ vm.host.setMaxClients(h.maxClients + 1) }, Modifier.width(90.dp)) { Line("+") }
            }
        }
        item { FocusCard({ vm.host.setAutoHost(!h.autoHost) }, Modifier.fillMaxWidth()) { Line("Start sharing when the app opens", "", if (h.autoHost) "ON" else "OFF") } }
        item { Text("Colour", fontSize = 22.sp, fontWeight = FontWeight.SemiBold) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                for (c in COLOURS) FocusCard({ vm.setAccent(c) }, Modifier.size(54.dp)) {
                    Box(Modifier.fillMaxSize().background(Color(c)), contentAlignment = Alignment.Center) { if (st.accent == c) Text("✓", color = Color.Black, fontSize = 26.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }
        item { Text("Sharing stops if the TV sleeps or closes the app. Set Settings > Apps > LocalShare TV > Battery to Unrestricted (wording differs per TV).", fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    if (rename) {
        var t by remember { mutableStateOf(h.hostName) }
        AlertDialog(
            onDismissRequest = { rename = false },
            title = { Text("Name guests see") },
            text = { OutlinedTextField(t, { if (it.length <= 24) t = it }, singleLine = true) },
            confirmButton = { TextButton({ vm.host.setHostName(t); rename = false }) { Text("Save") } },
            dismissButton = { TextButton({ rename = false }) { Text("Cancel") } },
        )
    }
}
