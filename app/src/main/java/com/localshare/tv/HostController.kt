package com.localshare.tv

import android.app.Application
import com.localshare.app.server.AssetProvider
import com.localshare.app.server.CompositeFileSource
import com.localshare.app.server.DirFileSource
import com.localshare.app.server.FileSource
import com.localshare.app.server.MiniServer
import com.localshare.app.server.ServerConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

data class HostOffer(val id: String, val from: String, val count: Int, val bytes: Long)
data class HostDevice(val id: String, val name: String, val ip: String, val perms: Int)
data class HostBlock(val id: String, val name: String, val ip: String)
data class HostLog(val time: Long, val kind: String, val who: String, val detail: String)

data class HostState(
    val offers: List<HostOffer> = emptyList(),
    val devices: List<HostDevice> = emptyList(),
    val waiting: List<HostDevice> = emptyList(),
    val blocks: List<HostBlock> = emptyList(),
    val log: List<HostLog> = emptyList(),
    val running: Boolean = false, val url: String = "", val nameUrl: String = "", val port: Int = 0, val token: String = "", val pin: String = "",
    val folders: List<String> = emptyList(), val gameOnly: Boolean = false, val usePin: Boolean = false, val error: String? = null,
    val askToJoin: Boolean = false, val maxClients: Int = 5, val gameEnabled: Boolean = true, val allowUploads: Boolean = false,
    val allowDelete: Boolean = false, val autoHost: Boolean = true, val hostName: String = "LocalShare TV",
    val gamesOff: String = "", val gamesSolo: String = "",
)

/** Hosts folders (and the games and chat) from the TV itself, with the same server the phone app uses. */
class HostController(private val app: Application, private val store: Store) {
    private val _s = MutableStateFlow(
        HostState(
            folders = store.hostFolders, gameOnly = store.hostGameOnly, usePin = store.flag("hpin", false),
            askToJoin = store.flag("hask", false), maxClients = store.num("hmax", 5), gameEnabled = store.flag("hgame", true),
            allowUploads = store.flag("hup", false), allowDelete = store.flag("hdel", false), autoHost = store.flag("hauto", true),
            hostName = store.text("hname", "LocalShare TV"), gamesOff = store.text("hgoff", ""), gamesSolo = store.text("hgsolo", ""),
        ),
    )
    val state: StateFlow<HostState> = _s.asStateFlow()
    private var server: MiniServer? = null
    private var mdns: com.localshare.app.server.MdnsResponder? = null
    private var lock: android.net.wifi.WifiManager.MulticastLock? = null
    private var lastIp: String? = null
    private val cfg = ServerConfig().apply {
        val s0 = _s.value
        hostName = s0.hostName; askToJoin = s0.askToJoin; maxClients = s0.maxClients; gameEnabled = s0.gameEnabled
        allowUploads = s0.allowUploads; allowDelete = s0.allowDelete; gamesOff = s0.gamesOff; gamesSolo = s0.gamesSolo
        setAccent(hex(store.accent))
    }

    private fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)
    fun setAccent(c: Int) = cfg.setAccent(hex(c))

    // folders
    fun addFolder(p: String) { if (p !in _s.value.folders) saveFolders(_s.value.folders + p) }
    fun removeFolder(p: String) = saveFolders(_s.value.folders - p)
    private fun saveFolders(l: List<String>) {
        store.hostFolders = l
        _s.update { it.copy(folders = l) }
        val m = server
        if (m != null) { cfg.gameOnly = _s.value.gameOnly || l.isEmpty(); m.setFileSource(source()) }
    }

    // settings that apply at once
    fun setAskToJoin(v: Boolean) { cfg.askToJoin = v; store.setFlag("hask", v); _s.update { it.copy(askToJoin = v) } }
    /** Games library: [on] shows the game to guests; [multi] lets them play together online (otherwise single-player). */
    fun setHubGame(id: String, on: Boolean, multi: Boolean) {
        fun upd(s: String, add: Boolean) = (s.split(',').filter { it.isNotEmpty() && it != id } + if (add) listOf(id) else emptyList()).joinToString(",")
        val off = upd(_s.value.gamesOff, !on); val solo = upd(_s.value.gamesSolo, !multi)
        cfg.gamesOff = off; cfg.gamesSolo = solo; store.setText("hgoff", off); store.setText("hgsolo", solo)
        _s.update { it.copy(gamesOff = off, gamesSolo = solo) }
    }
    fun setGameEnabled(v: Boolean) { cfg.gameEnabled = v; store.setFlag("hgame", v); _s.update { it.copy(gameEnabled = v) } }
    fun setAllowUploads(v: Boolean) { cfg.allowUploads = v; store.setFlag("hup", v); _s.update { it.copy(allowUploads = v) } }
    fun setAllowDelete(v: Boolean) { cfg.allowDelete = v; store.setFlag("hdel", v); _s.update { it.copy(allowDelete = v) } }
    fun setMaxClients(v: Int) { val n = v.coerceIn(1, 20); cfg.maxClients = n; store.setNum("hmax", n); _s.update { it.copy(maxClients = n) } }
    fun setAutoHost(v: Boolean) { store.setFlag("hauto", v); _s.update { it.copy(autoHost = v) } }
    fun setHostName(n: String) {
        val t = n.trim().take(24).ifEmpty { "TV" }
        cfg.hostName = t; store.setText("hname", t); _s.update { it.copy(hostName = t) }
    }

    // settings that need the server to start again
    fun toggleGameOnly() { val v = !_s.value.gameOnly; store.hostGameOnly = v; _s.update { it.copy(gameOnly = v) }; again() }
    fun togglePin() { val v = !_s.value.usePin; store.setFlag("hpin", v); _s.update { it.copy(usePin = v) }; again() }
    private fun again() { if (_s.value.running) { stop(); start(lastIp) } }

    // people
    fun approve(id: String, allow: Boolean) { server?.approve(id, allow) }
    fun kick(id: String) { server?.kick(id) }
    fun block(id: String) { server?.block(id) }
    fun unblock(id: String) { cfg.removeBlock(id) }
    fun setPerms(id: String, perms: Int) { server?.setPerms(id, perms) }
    fun answer(id: String, accept: Boolean) { server?.answerOffer(id, accept); _s.update { it.copy(offers = it.offers.filter { o -> o.id != id }) } }

    private fun source(): FileSource {
        val used = HashSet<String>()
        val m = LinkedHashMap<String, FileSource>()
        for (f in _s.value.folders) try { val d = File(f); m[CompositeFileSource.mountName(d.name, used)] = DirFileSource(d) } catch (e: Exception) { }
        return CompositeFileSource(m)
    }

    private fun snapshot(m: MiniServer) {
        val ss = m.sessions()
        val devices = ss.filter { !it.pending }.map { HostDevice(it.id, it.name, it.ip, it.perms) }
        val waiting = ss.filter { it.pending }.map { HostDevice(it.id, it.name, it.ip, it.perms) }
        val offers = m.pendingOffers().map { HostOffer(it.id, it.from, it.count, it.bytes) }
        val blocks = cfg.blocks().map { HostBlock(it.id, it.name, it.ip) }
        val log = cfg.log.recent().take(100).map { HostLog(it.time, it.kind, it.who, it.detail) }
        _s.update { it.copy(devices = devices, waiting = waiting, offers = offers, blocks = blocks, log = log) }
    }

    fun start(ip: String?) {
        val s = _s.value
        if (s.running) return
        if (ip == null) { _s.update { it.copy(error = "Connect this TV to Wi-Fi or Ethernet first") }; return }
        lastIp = ip
        val pin = if (s.usePin) (1000 + java.security.SecureRandom().nextInt(9000)).toString() else ""
        cfg.password = pin
        cfg.gameOnly = s.gameOnly || s.folders.isEmpty() // with no folder yet, still host the games and chat
        Thread {
            var err: String? = null
            for (port in 8088..8095) {
                val m = MiniServer(cfg, source(), AssetProvider { n -> try { app.assets.open("web/$n").use { it.readBytes() } } catch (e: java.io.IOException) { null } })
                try {
                    m.start(port)
                    server = m
                    Thread {
                        while (server === m) {
                            snapshot(m)
                            try { Thread.sleep(1000) } catch (e: InterruptedException) { return@Thread }
                        }
                    }.start()
                    var nameUrl = ""
                    try {
                        lock = (app.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager).createMulticastLock("ls-mdns").apply { setReferenceCounted(false); acquire() }
                        mdns = com.localshare.app.server.MdnsResponder(_s.value.hostName, listOf(ip)).also { it.start() }
                        nameUrl = "http://${mdns!!.host()}:$port"
                    } catch (e: Exception) { }
                    _s.update { it.copy(running = true, port = port, url = "http://$ip:$port", nameUrl = nameUrl, token = m.hostToken(), pin = pin, error = null) }
                    return@Thread
                } catch (e: Exception) { err = e.message; m.stop() }
            }
            _s.update { it.copy(error = "Could not start the server: $err") }
        }.start()
    }

    fun stop() {
        server?.stop(); server = null
        mdns?.stop(); mdns = null
        try { lock?.release() } catch (e: Exception) { }
        _s.update { it.copy(running = false, offers = emptyList(), devices = emptyList(), waiting = emptyList(), url = "", nameUrl = "", token = "", pin = "") }
    }
}

/** "5 GHz · 433 Mbps link" for the Wi-Fi this TV is on; empty on ethernet or when Android gives no answer. */
@Suppress("DEPRECATION")
fun wifiBand(ctx: android.content.Context): String = try {
    val wi = (ctx.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo
    val f = wi?.frequency ?: 0
    val band = when { f <= 0 -> ""; f in 2400..2500 -> "2.4 GHz"; f in 4900..5900 -> "5 GHz"; f >= 5925 -> "6 GHz"; else -> "$f MHz" }
    if (band.isEmpty()) "" else band + (if (wi.linkSpeed > 0) " · ${wi.linkSpeed} Mbps link" else "")
} catch (e: Exception) { "" }
