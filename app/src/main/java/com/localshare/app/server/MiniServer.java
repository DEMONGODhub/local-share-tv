package com.localshare.app.server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Small dependency-free HTTP/1.1 and WebSocket server on plain JDK sockets and the Java 8 API,
 * so it behaves the same on every Android version from 5.0 up.
 */
public final class MiniServer {
    public static final class SessionInfo {
        public final String id, name, ip;
        public final long since, lastSeen;
        public final int perms;
        public final boolean pending, manager;

        SessionInfo(Session s, int perms) {
            this.perms = perms;
            pending = s.pending;
            manager = (perms & ServerConfig.P_MANAGER) != 0;
            id = s.id;
            name = s.name;
            ip = s.ip;
            since = s.since;
            lastSeen = s.lastSeen;
        }
    }

    private static final class Session {
        final String token, id, name, ip, device;
        final boolean host;
        volatile boolean pending;
        volatile long lastChat;
        volatile long remoteWin;
        volatile int remoteCnt;
        final long since = System.currentTimeMillis();
        volatile long lastSeen = since;
        volatile String avKey = "";
        volatile byte[] avData;
        volatile String avMime = "";

        Session(String token, String id, String name, String ip, String device, boolean host) {
            this.token = token;
            this.id = id;
            this.name = name;
            this.ip = ip;
            this.device = device;
            this.host = host;
        }
    }

    private static final class Req {
        String method, path, ip;
        long bodyLen = -1; // set instead of reading the body, for streamed uploads
        final Map<String, String> q = new HashMap<String, String>();
        final Map<String, String> h = new HashMap<String, String>();
        final Map<String, String> form = new HashMap<String, String>();
    }

    /** Byte-capped least-recently-used cache of generated thumbnails. */
    private static final class ThumbCache {
        private final long cap;
        private long size;
        private final LinkedHashMap<String, byte[]> map = new LinkedHashMap<String, byte[]>(64, 0.75f, true);

        ThumbCache(long cap) {
            this.cap = cap;
        }

        synchronized void clear() {
            map.clear();
            size = 0;
        }

        synchronized byte[] get(String k) {
            return map.get(k);
        }

        synchronized void put(String k, byte[] v) {
            if (v.length > cap / 4) return;
            byte[] old = map.put(k, v);
            if (old != null) size -= old.length;
            size += v.length;
            Iterator<Map.Entry<String, byte[]>> it = map.entrySet().iterator();
            while (size > cap && it.hasNext()) {
                size -= it.next().getValue().length;
                it.remove();
            }
        }
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");
    private static final long ACTIVE_MS = 30000L; // a device occupies a slot while it pings within 30s
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    public final ServerConfig cfg;
    private volatile FileSource fs;
    private final AssetProvider assets;
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<String, Session>();
    private final ConcurrentHashMap<String, long[]> fails = new ConcurrentHashMap<String, long[]>();
    private final java.util.concurrent.atomic.AtomicInteger streams = new java.util.concurrent.atomic.AtomicInteger();
    private volatile ThumbCache thumbs = new ThumbCache(12L * 1024 * 1024);
    private volatile Semaphore thumbSlots = new Semaphore(3); // decoding photos is memory-hungry on low-end phones
    private final SecureRandom rnd = new SecureRandom();
    private final String hostToken = hex(16);
    private ServerSocket ss;
    private volatile boolean secure;
    private volatile java.lang.reflect.Method tlsWrap;
    private volatile javax.net.ssl.SSLSocketFactory tlsFactory; // set when HTTPS and plain HTTP can share the port

    /**
     * HTTPS port: a TLS handshake starts with byte 0x16. Anything else is someone who typed http://, so send them to the
     * https:// address instead of an empty reply. Returns the socket to serve, or null when the connection is finished.
     */
    private Socket tlsOrRedirect(Socket raw) {
        try {
            raw.setSoTimeout(10000);
            java.io.InputStream in = raw.getInputStream();
            int b = in.read();
            if (b < 0) { raw.close(); return null; }
            if (b == 0x16) {
                javax.net.ssl.SSLSocket t = (javax.net.ssl.SSLSocket) tlsWrap.invoke(tlsFactory, raw, new java.io.ByteArrayInputStream(new byte[] { (byte) b }), Boolean.TRUE);
                t.setUseClientMode(false);
                return t;
            }
            StringBuilder head = new StringBuilder().append((char) b);
            for (int c; head.length() < 4096 && (c = in.read()) >= 0; ) { // up to the end of the first line
                if (c == '\n') break;
                head.append((char) c);
            }
            String[] parts = head.toString().trim().split(" ");
            String path = parts.length > 1 && parts[1].startsWith("/") && parts[1].matches("[\\x21-\\x7E]*") ? parts[1] : "/";
            String loc = "https://" + raw.getLocalAddress().getHostAddress() + ":" + raw.getLocalPort() + path;
            byte[] out = ("HTTP/1.1 301 Moved Permanently\r\nLocation: " + loc + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1");
            raw.getOutputStream().write(out);
            raw.getOutputStream().flush();
            raw.close();
        } catch (Exception e) {
            try { raw.close(); } catch (IOException ignored) { }
        }
        return null;
    }

    /** The page may also reach this phone's own other addresses (never any other site), so it can follow the phone from Wi-Fi to hotspot. */
    private String altSrc() {
        StringBuilder b = new StringBuilder();
        String[] a = cfg.alts;
        for (int i = 0; i < a.length; i++) if (a[i].matches("https?://[0-9A-Za-z.:-]+")) b.append(' ').append(a[i]);
        return b.toString();
    }

    private String altsJson() {
        StringBuilder b = new StringBuilder("[");
        String[] a = cfg.alts;
        for (int i = 0; i < a.length; i++) {
            if (!a[i].matches("https?://[0-9A-Za-z.:-]+")) continue; // addresses only, never anything that could break the JSON
            if (b.length() > 1) b.append(',');
            b.append('"').append(a[i]).append('"');
        }
        return b.append(']').toString();
    }

    /** True while the server is answering over HTTPS. */
    public boolean secure() { return secure; }
    private ThreadPoolExecutor pool;
    private GameHub game;
    private PartyHub party;
    private final java.util.concurrent.atomic.AtomicLong fileOut = new java.util.concurrent.atomic.AtomicLong();

    /** Total file bytes sent to guests so far; the app turns the change into MB/s. */
    public long fileBytes() {
        return fileOut.get();
    }
    private final StreamHub stream = new StreamHub();

    private static final class ChatMsg {
        final long id, t;
        final String name, text, key;
        final boolean host, mgr;
        final int team, kind; // kind 0 = text, 1 = emoji reaction
        volatile byte[] img; // a small JPEG; only the newest few are kept
        ChatMsg(long id, String name, String text, boolean host, boolean mgr, String key, int team, int kind) {
            this.id = id; this.t = System.currentTimeMillis(); this.name = name; this.text = text; this.host = host; this.mgr = mgr;
            this.key = key; this.team = team; this.kind = kind;
        }
    }
    private final java.util.Set<String> chatMuted = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private volatile int chatSlowSec;
    private static final String[] REACTIONS = {"\u2764\ufe0f", "\ud83d\udd25", "\ud83d\ude02", "\ud83d\udc4f", "\ud83d\ude2e"};
    private static final int CHAT_IMG_MAX = 120000, CHAT_IMGS_KEPT = 20;

    private void addChat(ChatMsg m) {
        synchronized (chat) {
            chat.add(m);
            long now = System.currentTimeMillis();
            for (int i = chat.size() - 1; i >= 0; i--) if (chat.get(i).kind == 1 && now - chat.get(i).t > 20000) chat.remove(i); // reactions are fleeting
            while (chat.size() > 200) chat.remove(0);
            int imgs = 0;
            for (int i = chat.size() - 1; i >= 0; i--) if (chat.get(i).img != null && ++imgs > CHAT_IMGS_KEPT) chat.get(i).img = null;
        }
    }

    /** Shared checks for every way of speaking: muted, and the slow-mode wait. Writes the refusal and returns false. */
    private boolean chatGate(Session s, OutputStream out, boolean slowable) throws IOException {
        if (!s.host && chatMuted.contains(ServerConfig.permKey(s.device, s.ip))) { json(out, false, 403, err("The host muted you in the chat")); return false; }
        long now = System.currentTimeMillis();
        long gap = slowable && !mgr(s) ? Math.max(600, chatSlowSec * 1000L) : 600;
        if (now - s.lastChat < gap) {
            long w = (gap - (now - s.lastChat) + 999) / 1000;
            json(out, false, 429, err(gap > 1000 ? "Slow mode: wait " + w + " s" : "Slow down a little"));
            return false;
        }
        s.lastChat = now;
        return true;
    }

    private ChatMsg newMsg(Session s, String text, int kind) {
        return new ChatMsg(++chatSeq, s.name, text, s.host, !s.host && mgr(s), ServerConfig.permKey(s.device, s.ip), game == null ? 0 : game.teamOf(s.token), kind);
    }

    /** For the phone app: the latest messages as {name, text, "1" if from the host}. */
    public java.util.List<String[]> chatRecent(int n) {
        java.util.List<String[]> out = new java.util.ArrayList<String[]>();
        synchronized (chat) {
            for (int i = chat.size() - 1; i >= 0 && out.size() < n; i--) {
                ChatMsg m = chat.get(i);
                if (m.kind == 0) out.add(0, new String[]{m.name, m.img != null ? "\ud83d\udcf7 photo" : m.text, m.host ? "1" : "0"});
            }
        }
        return out;
    }

    /** One chat message for the phone app (no reactions). */
    public static final class ChatInfo {
        public final long id, t;
        public final String name, text;
        public final boolean host, mgr, img;
        public final int team;
        ChatInfo(ChatMsg m) { id = m.id; t = m.t; name = m.name; text = m.text; host = m.host; mgr = m.mgr; img = m.img != null; team = m.team; }
    }

    public java.util.List<ChatInfo> chatMessages(int n) {
        java.util.List<ChatInfo> out = new java.util.ArrayList<ChatInfo>();
        synchronized (chat) {
            for (int i = chat.size() - 1; i >= 0 && out.size() < n; i--) {
                ChatMsg m = chat.get(i);
                if (m.kind == 0) out.add(0, new ChatInfo(m));
            }
        }
        return out;
    }

    /** The JPEG of a chat picture, or null once it has been dropped to save memory. */
    public byte[] chatImage(long id) {
        synchronized (chat) { for (ChatMsg m : chat) if (m.id == id) return m.img; }
        return null;
    }

    /** The host sends a small JPEG (at most 120 KB) to everyone. */
    public boolean hostSayImage(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4 || jpeg.length > CHAT_IMG_MAX || (jpeg[0] & 255) != 0xff || (jpeg[1] & 255) != 0xd8) return false;
        synchronized (chat) {
            ChatMsg m = new ChatMsg(++chatSeq, "Host", "", true, false, "host", 0, 0);
            m.img = jpeg;
            addChat(m);
        }
        return true;
    }

    public void chatDelete(long id) {
        synchronized (chat) { for (int i = 0; i < chat.size(); i++) if (chat.get(i).id == id) { chat.remove(i); chatGen++; break; } } // pages reload their list when the generation moves
    }

    public void hostSay(String text) {
        if (text == null || text.trim().length() == 0) return;
        synchronized (chat) {
            addChat(new ChatMsg(++chatSeq, "Host", text.trim().substring(0, Math.min(300, text.trim().length())), true, false, "host", 0, 0));
        }
    }

    public int chatSlow() { return chatSlowSec; }

    public void setChatSlow(int sec) { chatSlowSec = Math.max(0, Math.min(60, sec)); }
    /** A guest's offer to send files to the host; nothing is stored until the host accepts. state 0 waiting, 1 accepted, 2 declined. */
    private static final class Offer {
        final String id, from, ip, token;
        final String[] names;
        final long[] sizes;
        final long t = System.currentTimeMillis();
        volatile int state, done;
        Offer(String id, Session s, String[] names, long[] sizes) { this.id = id; from = s.name; ip = s.ip; token = s.token; this.names = names; this.sizes = sizes; }
    }

    public static final class OfferInfo {
        public final String id, from, ip;
        public final int count;
        public final long bytes;
        OfferInfo(Offer o) { id = o.id; from = o.from; ip = o.ip; count = o.names.length; long b = 0; for (long z : o.sizes) b += z; bytes = b; }
    }

    private final java.util.LinkedHashMap<String, Offer> offers = new java.util.LinkedHashMap<String, Offer>();
    private final java.util.ArrayList<String[]> clips = new java.util.ArrayList<String[]>();
    private static final long OFFER_WAIT_MS = 120000L;

    /** The phone is short on memory: drop the thumbnail cache (it refills on demand). */
    public void trimMemory() { thumbs.clear(); }

    /** Offers still waiting for the host's answer. */
    public List<OfferInfo> pendingOffers() {
        List<OfferInfo> l = new ArrayList<OfferInfo>();
        long now = System.currentTimeMillis();
        synchronized (offers) { for (Offer o : offers.values()) if (o.state == 0 && now - o.t < OFFER_WAIT_MS) l.add(new OfferInfo(o)); }
        return l;
    }

    public void answerOffer(String id, boolean accept) {
        synchronized (offers) { Offer o = offers.get(id); if (o != null && o.state == 0) o.state = accept ? 1 : 2; }
    }

    /** Puts a line of text on the shared board that every joined device can read and copy. */
    public void addClip(String name, String text) {
        String t = text == null ? "" : text.trim();
        if (t.length() == 0) return;
        if (t.length() > 4000) t = t.substring(0, 4000);
        synchronized (clips) {
            clips.add(0, new String[]{String.valueOf(System.currentTimeMillis()), name, t});
            while (clips.size() > 30) clips.remove(clips.size() - 1);
        }
    }

    /** Received files go to the first shared folder. */
    private List<String> inboxDir() {
        try {
            for (FileSource.Entry e : fs.list(new ArrayList<String>())) if (e.dir) { List<String> d = new ArrayList<String>(); d.add(e.name); return d; }
        } catch (IOException ex) { }
        return null;
    }

    private final java.util.ArrayList<ChatMsg> chat = new java.util.ArrayList<ChatMsg>();
    private long chatSeq;
    private volatile int chatGen;
    private volatile int filesRev; // moves after every upload, delete, rename, move or save so open pages refresh
    private volatile Runnable onStopStream;
    private volatile boolean running;
    private int port;

    public MiniServer(ServerConfig cfg, FileSource fs, AssetProvider assets) {
        this.cfg = cfg;
        this.fs = fs;
        this.assets = assets;
    }

    public void setFileSource(FileSource f) {
        fs = f;
    }

    public synchronized void start(int port) throws IOException {
        if (running) return;
        javax.net.ssl.SSLContext tls = cfg.tls;
        secure = tls != null;
        tlsFactory = null;
        tlsWrap = null;
        if (tls != null) {
            javax.net.ssl.SSLSocketFactory f = tls.getSocketFactory();
            try { // can a connection's first byte be read before the handshake? Looked up by name: Android's SDK does not list it, the phone's TLS library may still have it
                java.lang.reflect.Method m = f.getClass().getMethod("createSocket", Socket.class, java.io.InputStream.class, boolean.class);
                if (m.getDeclaringClass() != javax.net.ssl.SSLSocketFactory.class) { // the library really implements it
                    try { m = javax.net.ssl.SSLSocketFactory.class.getMethod("createSocket", Socket.class, java.io.InputStream.class, boolean.class); } catch (NoSuchMethodException e) { m.setAccessible(true); }
                    tlsWrap = m;
                    tlsFactory = f;
                }
            } catch (Exception e) { tlsFactory = null; tlsWrap = null; }
        }
        ServerSocket s = tls != null && tlsFactory == null ? tls.getServerSocketFactory().createServerSocket() : new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(port));
        ss = s;
        this.port = s.getLocalPort();
        if (cfg.lowRam) {
            thumbs = new ThumbCache(4L * 1024 * 1024);
            thumbSlots = new Semaphore(1);
        }
        pool = new ThreadPoolExecutor(4, cfg.lowRam ? 48 : 160, 30, TimeUnit.SECONDS, new SynchronousQueue<Runnable>());
        game = new GameHub(cfg, pool, true);
        party = new PartyHub(cfg, pool);
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                acceptLoop();
            }
        }, "accept");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void stop() {
        running = false;
        try {
            if (ss != null) ss.close();
        } catch (IOException ignored) {
        }
        stream.stop();
        if (game != null) game.shutdown();
        if (party != null) party.shutdown();
        if (pool != null) pool.shutdownNow();
        sessions.clear();
    }

    public int port() {
        return port;
    }

    /** Secret the in-app browser uses to enter as host; accepted from loopback only. */
    public String hostToken() {
        return hostToken;
    }

    /** Devices active in the last 30 seconds, host excluded. */
    public List<SessionInfo> sessions() {
        long now = System.currentTimeMillis();
        List<SessionInfo> out = new ArrayList<SessionInfo>();
        for (Session s : sessions.values()) if (!s.host && now - s.lastSeen < ACTIVE_MS) out.add(new SessionInfo(s, cfg.perms(ServerConfig.permKey(s.device, s.ip))));
        Collections.sort(out, new Comparator<SessionInfo>() {
            @Override public int compare(SessionInfo a, SessionInfo b) {
                return a.since < b.since ? -1 : (a.since == b.since ? 0 : 1);
            }
        });
        return out;
    }

    public void kick(String id) {
        for (Session s : sessions.values()) {
            if (s.id.equals(id)) {
                cfg.log.add("kick", s.name, s.ip, "");
                drop(s);
            }
        }
    }

    public void kickAll() {
        for (Session s : sessions.values()) if (!s.host) drop(s);
    }

    /** Kicks and blocks by IP address and by browser device id, so a new tab can't slip back in. */
    public void block(String id) {
        Session t = null;
        for (Session s : sessions.values()) if (s.id.equals(id)) t = s;
        if (t == null || t.host) return;
        cfg.addBlock(new ServerConfig.Block(hex(6), t.name, t.ip, t.device));
        cfg.log.add("block", t.name, t.ip, "");
        for (Session s : sessions.values()) {
            if (!s.host && (s.ip.equals(t.ip) || (t.device.length() > 0 && t.device.equals(s.device)))) drop(s);
        }
    }

    private void drop(Session s) {
        sessions.remove(s.token);
        if (game != null) game.drop(s.token);
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = ss.accept();
                String ip = s.getInetAddress().getHostAddress();
                int pct = ip.indexOf('%');
                if (pct > 0) ip = ip.substring(0, pct);
                final String fip = ip;
                if (!isLoopback(fip) && cfg.isBlocked(fip, null)) {
                    s.close();
                    continue;
                }
                java.util.concurrent.atomic.AtomicInteger open = conns.get(fip); // not computeIfAbsent: that needs Android 7
                if (open == null) {
                    java.util.concurrent.atomic.AtomicInteger fresh = new java.util.concurrent.atomic.AtomicInteger();
                    open = ((ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>) conns).putIfAbsent(fip, fresh);
                    if (open == null) open = fresh;
                }
                final java.util.concurrent.atomic.AtomicInteger cnt = open;
                if (cnt.incrementAndGet() > MAX_CONN_PER_IP && !isLoopback(fip)) { // one device cannot use up every connection
                    cnt.decrementAndGet();
                    s.close();
                    continue;
                }
                try {
                    pool.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                Socket t = tlsFactory != null ? tlsOrRedirect(s) : s;
                                if (t != null) handle(t, fip);
                            } finally {
                                cnt.decrementAndGet();
                            }
                        }
                    });
                } catch (RejectedExecutionException e) {
                    cnt.decrementAndGet();
                    s.close();
                }
            } catch (IOException e) {
                if (!running) return;
            }
        }
    }

    private static final int MAX_CONN_PER_IP = 64;
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> conns = new ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>();

    private void handle(Socket s, String ip) {
        try {
            s.setSoTimeout(20000);
            s.setTcpNoDelay(true);
            try { s.setSendBufferSize(262144); } catch (Exception ignored) { } // lets big files keep the Wi-Fi busy between reads
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 32768);
            while (running) {
                Req r = parse(in, ip);
                if (r == null) break;
                long t0 = System.nanoTime();
                boolean keep = route(r, s, in, out);
                ServerConfig.Sink ps = cfg.perf;
                if (ps != null && r.path != null && r.path.startsWith("/api/") && !r.path.equals("/api/file") && !r.path.equals("/api/zip") && !r.path.startsWith("/api/stream")) {
                    long ms = (System.nanoTime() - t0) / 1000000L;
                    if (ms >= 400) ps.line("slow " + r.method + " " + r.path + " " + ms + " ms");
                }
                out.flush();
                if (!keep) break;
            }
        } catch (SocketTimeoutException ignored) {
        } catch (IOException ignored) {
        } catch (RuntimeException ignored) {
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) throw new IOException("line too long");
        }
        if (c == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static void parseForm(String s, Map<String, String> into) {
        if (s == null || s.length() == 0) return;
        for (String kv : s.split("&")) {
            int i = kv.indexOf('=');
            try {
                String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), "UTF-8");
                String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), "UTF-8");
                into.put(k, v);
            } catch (Exception ignored) {
            }
        }
    }

    private Req parse(InputStream in, String ip) throws IOException {
        String line = readLine(in);
        if (line == null || line.length() == 0) return null;
        String[] p = line.split(" ");
        if (p.length < 3) return null;
        Req r = new Req();
        r.ip = ip;
        r.method = p[0];
        String target = p[1];
        int qi = target.indexOf('?');
        String rawPath = qi < 0 ? target : target.substring(0, qi);
        try {
            r.path = URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return null;
        }
        parseForm(qi < 0 ? "" : target.substring(qi + 1), r.q);
        String hl;
        int n = 0, hb = 0;
        while ((hl = readLine(in)) != null && hl.length() > 0) {
            if (++n > 64 || (hb += hl.length()) > 32768) throw new IOException("too many headers");
            int ci = hl.indexOf(':');
            if (ci > 0) r.h.put(hl.substring(0, ci).trim().toLowerCase(), hl.substring(ci + 1).trim());
        }
        String cl = r.h.get("content-length");
        if (cl != null) {
            int len;
            try {
                len = Integer.parseInt(cl);
            } catch (NumberFormatException e) {
                return null;
            }
            if (len >= 0 && r.method.equals("POST") && (r.path.equals("/api/upload") || r.path.equals("/api/inbox") || r.path.equals("/api/save") || r.path.equals("/api/avatar") || r.path.equals("/api/chat/img"))) {
                r.bodyLen = len;
                return r;
            }
            if (len < 0 || len > 4096) throw new IOException("body too large");
            byte[] b = new byte[len];
            int o = 0;
            while (o < len) {
                int k = in.read(b, o, len - o);
                if (k < 0) throw new IOException("eof");
                o += k;
            }
            parseForm(new String(b, UTF8), r.form);
        }
        return r;
    }

    private static String reason(int c) {
        switch (c) {
            case 200: return "OK";
            case 101: return "Switching Protocols";
            case 206: return "Partial Content";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 413: return "Payload Too Large";
            case 416: return "Range Not Satisfiable";
            case 429: return "Too Many Requests";
            case 503: return "Service Unavailable";
            default: return "Error";
        }
    }

    private static void head(OutputStream out, int code, String ctype, long len, String... extra) throws IOException {
        StringBuilder h = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        if (ctype != null) h.append("Content-Type: ").append(ctype).append("\r\n");
        h.append("Content-Length: ").append(len).append("\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: SAMEORIGIN\r\nReferrer-Policy: no-referrer\r\n");
        for (String e : extra) h.append(e).append("\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes(LATIN1));
    }

    private static void send(OutputStream out, boolean isHead, int code, String ctype, byte[] body, String... extra) throws IOException {
        head(out, code, ctype, body.length, extra);
        if (!isHead) out.write(body);
    }

    private static void json(OutputStream out, boolean isHead, int code, String body, String... extra) throws IOException {
        String[] e = new String[extra.length + 1];
        e[0] = "Cache-Control: no-store";
        System.arraycopy(extra, 0, e, 1, extra.length);
        send(out, isHead, code, "application/json; charset=utf-8", body.getBytes(UTF8), e);
    }

    private static String err(String msg) {
        return "{\"error\":" + Util.q(msg) + "}";
    }

    private static String cookie(Req r, String name) {
        String c = r.h.get("cookie");
        if (c == null) return null;
        for (String part : c.split(";")) {
            part = part.trim();
            if (part.startsWith(name + "=")) return part.substring(name.length() + 1);
        }
        return null;
    }

    private Session sessionOf(Req r) {
        String t = cookie(r, "ls_token");
        if (t == null) return null;
        Session s = sessions.get(t);
        if (s == null) return null;
        if (!s.host && cfg.sessionMs > 0 && System.currentTimeMillis() - s.since > cfg.sessionMs) {
            drop(s);
            return null;
        }
        return s;
    }

    private int activeCount(Session except) {
        long now = System.currentTimeMillis();
        int n = 0;
        for (Session s : sessions.values()) if (!s.host && !s.pending && s != except && now - s.lastSeen < ACTIVE_MS) n++;
        return n;
    }

    private int permsOf(Session s) {
        return s == null || s.host ? 0 : cfg.perms(ServerConfig.permKey(s.device, s.ip));
    }

    /** The host, or someone the host made a manager. */
    private boolean adm(Session s) {
        return s != null && s.host;
    }

    /** The host, or a manager: someone the host trusts to run the game (modes, powers, spectators). */
    private boolean mgr(Session s) {
        return s != null && (s.host || (permsOf(s) & ServerConfig.P_MANAGER) != 0);
    }

    /** True when this guest may only play the game: the whole phone is in game-only mode, or this device was set to it. */
    private boolean gameOnly(Session s) {
        return s != null && !adm(s) && (cfg.gameOnly || (permsOf(s) & ServerConfig.P_GAME_ONLY) != 0);
    }

    /** The host, anyone the host allowed on the Devices tab, or everyone when the host turned the remote on for all. */
    private boolean canRemote(Session s) {
        return s != null && !s.pending && (adm(s) || (!gameOnly(s) && (cfg.remote || (permsOf(s) & ServerConfig.P_REMOTE) != 0)));
    }

    private boolean canUpload(Session s) {
        return s != null && (adm(s) || (!gameOnly(s) && (cfg.allowUploads || (permsOf(s) & ServerConfig.P_UPLOAD) != 0)));
    }

    private boolean canDelete(Session s) {
        return s != null && (adm(s) || (!gameOnly(s) && (cfg.allowDelete || (permsOf(s) & ServerConfig.P_DELETE) != 0)));
    }

    private boolean canRename(Session s) {
        return s != null && (adm(s) || (!gameOnly(s) && (permsOf(s) & ServerConfig.P_RENAME) != 0));
    }

    private boolean canMove(Session s) {
        return s != null && (adm(s) || (!gameOnly(s) && (permsOf(s) & ServerConfig.P_MOVE) != 0));
    }

    private boolean canEdit(Session s) {
        return s != null && (adm(s) || (!gameOnly(s) && (cfg.devEdit || (permsOf(s) & ServerConfig.P_EDIT) != 0)));
    }

    /** Like auth, but also refuses guests who may only play the game. */
    private Session authFiles(Req r, OutputStream out, boolean isHead) throws IOException {
        Session s = auth(r, out, isHead);
        if (s != null && gameOnly(s)) {
            json(out, isHead, 403, err("This device can only play the game"));
            return null;
        }
        return s;
    }

    /** Host-side: change what one connected device may do. */
    public void setPerms(String id, int perms) {
        for (Session s : sessions.values()) {
            if (s.id.equals(id) && !s.host) {
                cfg.setPerms(ServerConfig.permKey(s.device, s.ip), perms);
                cfg.log.add("perms", s.name, s.ip, "");
            }
        }
    }

    /** Returns the session, or writes an error response and returns null. */
    private Session auth(Req r, OutputStream out, boolean isHead) throws IOException {
        Session s = sessionOf(r);
        if (s == null) {
            json(out, isHead, 401, err("auth"));
            return null;
        }
        if (s.pending) {
            s.lastSeen = System.currentTimeMillis();
            json(out, isHead, 403, "{\"error\":\"Waiting for the host to let you in\",\"pending\":true}");
            return null;
        }
        if (!s.host) {
            if (cfg.isBlocked(s.ip, s.device) || cfg.isBlocked(r.ip, s.device)) {
                drop(s);
                json(out, isHead, 403, err("blocked"));
                return null;
            }
            long now = System.currentTimeMillis();
            if (now - s.lastSeen > ACTIVE_MS && activeCount(s) >= cfg.maxClients) {
                json(out, isHead, 429, err("full"));
                return null;
            }
        }
        s.lastSeen = System.currentTimeMillis();
        return s;
    }

    private String hex(int bytes) {
        byte[] b = new byte[bytes];
        rnd.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static boolean isLoopback(String ip) {
        return ip.equals("127.0.0.1") || ip.equals("::1") || ip.equals("0:0:0:0:0:0:0:1");
    }

    /** Browsers always send Origin on POST and WebSocket; a mismatch means another site is driving the request. */
    private static final java.util.Set<String> REMOTE_KEYS = new java.util.HashSet<String>(java.util.Arrays.asList(
            "up", "down", "left", "right", "ok", "back", "home", "volup", "voldown", "mute", "playpause", "text", "del"));
    private final List<String> remoteQ = new ArrayList<String>();
    private volatile long tvSeen;

    /** A LocalShare TV asked for commands within the last 30 s. */
    private boolean tvHere() {
        return System.currentTimeMillis() - tvSeen < 30000;
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (String x : l) {
            if (sb.length() > 0) sb.append(',');
            sb.append(x);
        }
        return sb.toString();
    }

    private static boolean sameOrigin(Req r) {
        String origin = r.h.get("origin"), host = r.h.get("host");
        if (origin == null) return true;
        int i = origin.indexOf("//");
        return host != null && i >= 0 && origin.substring(i + 2).equalsIgnoreCase(host);
    }

    private void login(Req r, OutputStream out) throws IOException {
        String device = Util.cleanId(r.form.get("device"));
        String name = Util.cleanName(r.form.get("name"));
        boolean host = false;
        String ht = r.form.get("hostToken");
        if (ht != null && ht.length() > 0) {
            if (!isLoopback(r.ip) || !Util.safeEq(ht, hostToken)) {
                json(out, false, 403, err("bad host token"));
                return;
            }
            host = true;
        }
        long now = System.currentTimeMillis();
        String invTok = r.form.get("invite");
        String dkey = ServerConfig.permKey(device, r.ip);
        boolean viaInv = !host && ((invTok != null && cfg.invite(invTok) != null) || cfg.granted(dkey));
        if (!host) {
            if (cfg.isBlocked(r.ip, device)) {
                cfg.log.add("blocked", name, r.ip, "login refused");
                json(out, false, 403, err("blocked"));
                return;
            }
            long[] f = fails.get(r.ip);
            if (f != null && f[1] > now) {
                cfg.log.add("denied", name, r.ip, "locked out");
                json(out, false, 429, "{\"error\":\"Too many wrong passwords\",\"retry\":" + ((f[1] - now) / 1000 + 1) + "}");
                return;
            }
            String pw = cfg.password;
            if (pw.length() > 0 && !viaInv && !Util.safeEq(pw, r.form.get("password"))) {
                synchronized (fails) {
                    if (fails.size() > 500) for (java.util.Iterator<long[]> it = fails.values().iterator(); it.hasNext(); ) { long[] o = it.next(); if (o[1] != 0 && o[1] <= now) it.remove(); }
                    long[] g = fails.get(r.ip);
                    if (g == null) {
                        g = new long[3]; // tries, locked until, times locked so far
                        fails.put(r.ip, g);
                    }
                    if (g[1] != 0 && g[1] <= now) {
                        g[0] = 0;
                        g[1] = 0;
                    }
                    if (++g[0] >= 5) {
                        g[2]++;
                        g[1] = now + Math.min(900000L, 60000L << (int) Math.min(4, g[2] - 1)); // 1, 2, 4, 8, 15 min
                        g[0] = 0;
                    }
                }
                cfg.log.add("denied", name, r.ip, "wrong password");
                json(out, false, 401, err("Wrong password"));
                return;
            }
            fails.remove(r.ip);
            if (device.length() > 0) for (Session s : sessions.values()) if (!s.host && device.equals(s.device)) drop(s);
            if (name.length() > 0 && nameInUse(name, r.ip)) {
                String alt = name;
                for (int i = 2; i < 100 && nameInUse(alt, r.ip); i++) alt = name + " " + i;
                json(out, false, 409, "{\"error\":" + Util.q("That name is already taken. Try \"" + alt + "\" or pick another one.") + ",\"taken\":true}");
                return;
            }
            if (activeCount(null) >= cfg.maxClients) {
                cfg.log.add("full", name, r.ip, "room full");
                json(out, false, 429, "{\"error\":\"Room is full\",\"max\":" + cfg.maxClients + "}");
                return;
            }
        } else {
            for (Session s : sessions.values()) if (s.host) drop(s);
        }
        if (name.length() == 0) {
            name = host ? "Host" : "Guest " + (100 + rnd.nextInt(900));
            for (int i = 0; !host && i < 20 && nameInUse(name, r.ip); i++) name = "Guest " + (100 + rnd.nextInt(900));
        }
        boolean pend = false;
        if (!host && !viaInv && cfg.askToJoin && (cfg.perms(ServerConfig.permKey(device, r.ip)) & (ServerConfig.P_TRUSTED | ServerConfig.P_MANAGER)) == 0) {
            int waiting = 0;
            for (Session w : sessions.values()) if (w.pending && now - w.lastSeen < ACTIVE_MS) waiting++;
            if (waiting >= 10) {
                json(out, false, 429, err("Too many people are waiting for the host. Try again in a minute."));
                return;
            }
            pend = true;
        }
        if (!host && invTok != null && cfg.invite(invTok) != null) {
            cfg.useInvite(invTok, dkey);
            cfg.log.add("join", name, r.ip, "with an invite link");
        } else if (!host) cfg.log.add(pend ? "request" : "join", name, r.ip, "");
        String token = hex(16);
        Session s = new Session(token, hex(4), name, r.ip, device, host);
        s.pending = pend;
        sessions.put(token, s);
        json(out, false, 200, "{\"ok\":true,\"name\":" + Util.q(name) + ",\"host\":" + host + ",\"pending\":" + pend + "}",
                "Set-Cookie: ls_token=" + token + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=86400" + (secure ? "; Secure" : ""));
    }

    /** True when another signed-in person (or the host) is already using this name; compared without case or extra spaces. */
    private boolean nameInUse(String name, String ip) {
        String n = name.trim().toLowerCase(java.util.Locale.ROOT);
        long now = System.currentTimeMillis();
        for (Session s : sessions.values()) {
            if (!s.host && now - s.lastSeen >= ACTIVE_MS) continue;
            if (s.name.trim().toLowerCase(java.util.Locale.ROOT).equals(n)) return true;
        }
        return false;
    }

    /** @return true when the connection may be reused for another request */
    private boolean route(Req r, Socket sock, InputStream in, OutputStream out) throws IOException {
        boolean isHead = r.method.equals("HEAD");
        boolean get = r.method.equals("GET") || isHead;
        boolean post = r.method.equals("POST");
        if (!get && !post) {
            json(out, false, 405, err("method"));
            return false;
        }
        String path = r.path;

        if (get && (path.equals("/") || path.equals("/index.html"))) return asset(out, isHead, "index.html", "text/html; charset=utf-8", "no-cache", false);
        if (get && path.startsWith("/static/")) {
            String n = path.substring(8);
            return asset(out, isHead, n, staticType(n), n.endsWith(".html") ? "no-cache" : "public, max-age=86400", String.valueOf(r.h.get("accept-encoding")).contains("gzip"));
        }
        if (get && path.startsWith("/play/")) { // bundled open-source games: /play/<game>/<file...> (new path in v2.60.7 so browsers drop copies cached from /g/)
            String n = "games/" + path.substring(6);
            return asset(out, isHead, n, staticType(n), "public, max-age=300", false);
        }
        if (get && path.equals("/api/info")) {
            Session s = sessionOf(r);
            if (s != null && s.pending) s.lastSeen = System.currentTimeMillis();
            json(out, isHead, 200, "{\"ac\":" + Util.q(cfg.accent) + ",\"needPassword\":" + (cfg.password.length() > 0) + ",\"gameMode\":" + cfg.gameMode + ",\"gamesOff\":" + Util.q(cfg.gamesOff) + ",\"gamesSolo\":" + Util.q(cfg.gamesSolo)
                    + ",\"gameEnabled\":" + (cfg.gameEnabled || gameOnly(s))
                    + ",\"tv\":" + (canRemote(s) && tvHere())+ ",\"max\":" + cfg.maxClients + ",\"active\":" + activeCount(null) + ",\"authed\":" + (s != null) + ",\"pending\":" + (s != null && s.pending) + ",\"manager\":" + (mgr(s) && !s.host) + ",\"live\":" + (stream.isLive() && s != null && !s.pending && !gameOnly(s))
                    + ",\"name\":" + Util.q(s == null ? "" : s.name) + ",\"host\":" + (s != null && s.host)
                    + ",\"canUpload\":" + canUpload(s) + ",\"canDelete\":" + canDelete(s) + ",\"canRename\":" + canRename(s)
                    + ",\"canMove\":" + canMove(s) + ",\"canEdit\":" + canEdit(s) + ",\"gameOnly\":" + gameOnly(s) + ",\"maxUpload\":" + cfg.maxUploadBytes
                    + (s != null && !s.pending ? ",\"hostName\":" + Util.q(cfg.hostName) + ",\"hostPic\":" + (cfg.hostPic == null ? 0 : cfg.hostPicVer) : "") + "}");
            return true;
        }
        if (post && path.equals("/api/login")) {
            login(r, out);
            return true;
        }
        if (post && path.equals("/api/logout")) {
            Session s = sessionOf(r);
            if (s != null) drop(s);
            json(out, false, 200, "{\"ok\":true}", "Set-Cookie: ls_token=; Path=/; HttpOnly; Max-Age=0");
            return true;
        }
        if (get && path.equals("/api/invite")) { // does this invite link still work? (asked before the guest has signed in)
            ServerConfig.Invite iv = cfg.invite(r.q.get("t"));
            json(out, isHead, 200, iv == null ? "{\"valid\":false}" : "{\"valid\":true,\"minutes\":" + Math.max(1, (iv.expires - System.currentTimeMillis()) / 60000) + "}");
            return true;
        }
        if (get && path.equals("/api/ping")) {
            Session s = auth(r, out, isHead);
            if (s == null) return true;
            json(out, isHead, 200, "{\"ok\":true,\"up\":" + canUpload(s) + ",\"del\":" + canDelete(s) + ",\"ren\":" + canRename(s)
                    + ",\"mov\":" + canMove(s) + ",\"edt\":" + canEdit(s) + ",\"go\":" + gameOnly(s) + ",\"live\":" + (stream.isLive() && !gameOnly(s)) + ",\"tv\":" + (canRemote(s) && tvHere()) + ",\"ac\":" + Util.q(cfg.accent) + ",\"hp\":" + (cfg.hostPic == null ? 0 : cfg.hostPicVer) + ",\"hn\":" + Util.q(cfg.hostName) + ",\"adm\":" + adm(s) + ",\"mgr\":" + mgr(s) + ",\"req\":" + (adm(s) ? pendingCount() : 0) + ",\"fv\":" + filesRev + ",\"alts\":" + altsJson() + "}");
            return true;
        }
        if (get && path.equals("/api/list")) {
            Session s = authFiles(r, out, isHead);
            if (s == null) return true;
            return list(r, s, out, isHead);
        }
        if (get && path.equals("/api/file")) {
            Session s = authFiles(r, out, isHead);
            if (s == null) return true;
            return file(r, s, out, isHead);
        }
        if (get && path.equals("/api/thumb")) {
            if (authFiles(r, out, isHead) == null) return true;
            return thumb(r, out, isHead);
        }
        if (get && path.equals("/api/zip")) {
            Session s = authFiles(r, out, isHead);
            if (s == null) return true;
            return zip(r, s, out);
        }
        if (post && path.equals("/api/offer")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!sameOrigin(r)) { json(out, false, 403, err("bad origin")); return true; }
            if (s.host || gameOnly(s)) { json(out, false, 403, err("Not allowed here")); return true; }
            if (inboxDir() == null) { json(out, false, 409, err("This host has no folder to receive files")); return true; }
            String[] nm = (r.form.get("names") == null ? "" : r.form.get("names")).split("\n");
            String[] sz = (r.form.get("sizes") == null ? "" : r.form.get("sizes")).split(",");
            if (nm.length == 0 || nm.length > 50 || nm.length != sz.length) { json(out, false, 400, err("Pick 1 to 50 files")); return true; }
            long[] sizes = new long[nm.length];
            try {
                for (int i = 0; i < nm.length; i++) {
                    nm[i] = cleanFileName(nm[i]);
                    sizes[i] = Long.parseLong(sz[i].trim());
                    if (nm[i] == null || sizes[i] < 0 || sizes[i] > cfg.maxUploadBytes) throw new NumberFormatException();
                }
            } catch (NumberFormatException e) { json(out, false, 400, err("A file name or size is not allowed")); return true; }
            Offer o;
            synchronized (offers) {
                long now = System.currentTimeMillis();
                java.util.Iterator<Offer> it = offers.values().iterator();
                while (it.hasNext()) if (now - it.next().t > 600000L) it.remove();
                int waiting = 0;
                for (Offer x : offers.values()) if (x.state == 0) waiting++;
                if (waiting >= 5) { json(out, false, 429, err("The host has too many waiting requests")); return true; }
                o = new Offer(hex(6), s, nm, sizes);
                offers.put(o.id, o);
            }
            cfg.log.add("offer", s.name, s.ip, nm.length + " file(s) offered");
            json(out, false, 200, "{\"ok\":true,\"id\":" + Util.q(o.id) + "}");
            return true;
        }
        if (get && path.equals("/api/offer")) {
            Session s = auth(r, out, isHead);
            if (s == null) return true;
            Offer o;
            synchronized (offers) { o = offers.get(r.q.get("id")); }
            if (o == null || !o.token.equals(s.token)) { json(out, isHead, 404, err("Unknown request")); return true; }
            if (o.state == 0 && System.currentTimeMillis() - o.t >= OFFER_WAIT_MS) o.state = 2;
            json(out, isHead, 200, "{\"state\":" + Util.q(o.state == 0 ? "pending" : o.state == 1 ? "accepted" : "declined") + ",\"done\":" + o.done + ",\"total\":" + o.names.length + "}");
            return true;
        }
        if (post && path.equals("/api/inbox")) {
            Session s = auth(r, out, false);
            if (s == null) return false;
            Offer o;
            synchronized (offers) { o = offers.get(r.q.get("id")); }
            int i = -1;
            try { i = Integer.parseInt(r.q.get("i")); } catch (RuntimeException e) { }
            List<String> d = inboxDir();
            if (o == null || !o.token.equals(s.token) || o.state != 1 || i < 0 || i >= o.names.length || d == null || r.bodyLen != o.sizes[i]) {
                json(out, false, 403, err("The host has not accepted this file"));
                return false;
            }
            r.q.put("path", pathStr(d));
            r.q.put("name", o.names[i]);
            boolean ok = upload(r, s, in, out, true);
            if (ok) o.done++;
            return ok;
        }
        if (get && path.equals("/api/clip")) {
            Session s = auth(r, out, isHead);
            if (s == null) return true;
            StringBuilder sb = new StringBuilder("[");
            synchronized (clips) {
                for (String[] c : clips) {
                    if (sb.length() > 1) sb.append(',');
                    sb.append("{\"t\":").append(c[0]).append(",\"name\":").append(Util.q(c[1])).append(",\"text\":").append(Util.q(c[2])).append('}');
                }
            }
            json(out, isHead, 200, sb.append(']').toString());
            return true;
        }
        if (post && path.equals("/api/clip")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!sameOrigin(r)) { json(out, false, 403, err("bad origin")); return true; }
            String t = r.form.get("text") == null ? "" : r.form.get("text").trim();
            if (gameOnly(s) || t.length() == 0) { json(out, false, 400, err("Nothing to share")); return true; }
            addClip(s.host ? "Host" : s.name, t);
            json(out, false, 200, "{\"ok\":true}");
            return true;
        }
        if (post && path.equals("/api/upload")) {
            Session s = authFiles(r, out, false);
            if (s == null) return false;
            try { return upload(r, s, in, out, false); } finally { filesRev++; }
        }
        if (post && path.equals("/api/delete")) {
            Session s = authFiles(r, out, false);
            if (s == null) return true;
            try { return delete(r, s, out); } finally { filesRev++; }
        }
        if (post && path.equals("/api/rename")) {
            Session s = authFiles(r, out, false);
            if (s == null) return true;
            try { return rename(r, s, out); } finally { filesRev++; }
        }
        if (post && path.equals("/api/move")) {
            Session s = authFiles(r, out, false);
            if (s == null) return true;
            try { return move(r, s, out); } finally { filesRev++; }
        }
        if (post && path.equals("/api/save")) {
            Session s = authFiles(r, out, false);
            if (s == null) return false;
            try { return save(r, s, in, out); } finally { filesRev++; }
        }
        if (post && path.equals("/api/avatar")) {
            Session s = auth(r, out, false);
            if (s == null) return false;
            return setAvatar(r, s, in, out);
        }
        if (get && path.equals("/api/avatar")) {
            if (auth(r, out, isHead) == null) return true;
            return avatar(r, out, isHead);
        }
        if (get && path.equals("/api/players")) {
            Session s = auth(r, out, isHead);
            if (s == null) return true;
            if (!mgr(s)) {
                json(out, isHead, 403, err("Only the host can see this"));
                return true;
            }
            json(out, isHead, 200, game == null ? "[]" : game.rosterJson());
            return true;
        }
        if (path.equals("/api/gamerules") && (post || !isHead)) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (post) {
                if (!mgr(s) || !sameOrigin(r)) {
                    json(out, false, 403, err("Only the host can change the game rules"));
                    return true;
                }
                String k = r.form.get("k");
                int v = 0;
                try { v = Integer.parseInt(r.form.get("v")); } catch (RuntimeException e) { }
                if (k == null || !cfg.setRule(k, v)) {
                    json(out, false, 400, err("Unknown rule"));
                    return true;
                }
                cfg.log.add("mode", "Host", "", "Game rule " + k + " = " + v);
            }
            json(out, isHead, 200, "{\"teams\":" + cfg.gameTeams + ",\"shots\":" + cfg.gameShots + ",\"bots\":" + cfg.gameBots + ",\"zone\":" + cfg.gameZone + ",\"health\":" + cfg.gameHealth + "}");
            return true;
        }
        if (path.equals("/api/hall")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (post) {
                if (!adm(s) || !sameOrigin(r)) {
                    json(out, false, 403, err("Only the host can clear the hall of fame"));
                    return true;
                }
                cfg.clearRecords();
                json(out, false, 200, "{\"ok\":true}");
                return true;
            }
            json(out, isHead, 200, cfg.hallJson(10));
            return true;
        }
        if (post && path.equals("/api/gamemode")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!mgr(s) || !sameOrigin(r)) {
                json(out, false, 403, err("Only the host can change the game mode"));
                return true;
            }
            cfg.setGameMode("1".equals(r.form.get("mode")) ? 1 : 0);
            cfg.log.add("mode", "Host", "", cfg.gameMode == 1 ? "Battle Royale" : "PvP");
            json(out, false, 200, "{\"ok\":true,\"mode\":" + cfg.gameMode + "}");
            return true;
        }
        if (post && path.equals("/api/power")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!mgr(s) || !sameOrigin(r)) {
                json(out, false, 403, err("Only the host can give powers"));
                return true;
            }
            int n = grantPower(r.form.get("id"), r.form.get("power"));
            json(out, false, n > 0 ? 200 : 400, n > 0 ? "{\"ok\":true,\"n\":" + n + "}" : err("No such player or power"));
            return true;
        }
        if (post && path.equals("/api/spectate")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!mgr(s) || !sameOrigin(r)) {
                json(out, false, 403, err("Only the host can make someone a spectator"));
                return true;
            }
            boolean on = "1".equals(r.form.get("on"));
            boolean ok = game != null && r.form.get("id") != null && game.setSpectator(r.form.get("id"), on);
            if (ok) cfg.log.add("spectate", "Host", "", on ? "spectator on" : "spectator off");
            json(out, false, ok ? 200 : 404, ok ? "{\"ok\":true}" : err("No such player"));
            return true;
        }
        if (get && path.equals("/api/requests")) {
            Session s = auth(r, out, isHead);
            if (s == null) return true;
            if (!adm(s)) { json(out, isHead, 403, err("Only the host can see this")); return true; }
            json(out, isHead, 200, requestsJson());
            return true;
        }
        if (post && path.equals("/api/approve")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!adm(s) || !sameOrigin(r)) { json(out, false, 403, err("Only the host can let people in")); return true; }
            boolean ok = approve(r.form.get("id"), !"0".equals(r.form.get("allow")));
            json(out, false, ok ? 200 : 409, ok ? "{\"ok\":true}" : err("The room is full"));
            return true;
        }
        if (post && path.equals("/api/screen/stop")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!adm(s) || !sameOrigin(r)) { json(out, false, 403, err("Only the host can stop the screen share")); return true; }
            Runnable cb = onStopStream;
            if (cb != null) cb.run(); else stream.stop();
            json(out, false, 200, "{\"ok\":true}");
            return true;
        }
        if (get && path.equals("/api/chat")) {
            Session s = auth(r, out, isHead);
            if (s == null) return true;
            long after = 0;
            try { String a = r.q.get("after"); if (a != null) after = Long.parseLong(a); } catch (NumberFormatException e) { }
            StringBuilder sb = new StringBuilder("[");
            long last;
            synchronized (chat) {
                last = chatSeq;
                if (after > last) after = 0; // the chat was cleared since this page last asked
                for (ChatMsg m : chat) {
                    if (m.id <= after) continue;
                    if (sb.length() > 1) sb.append(',');
                    sb.append("{\"id\":").append(m.id).append(",\"t\":").append(m.t).append(",\"name\":").append(Util.q(m.name))
                            .append(",\"text\":").append(Util.q(m.text)).append(",\"host\":").append(m.host).append(",\"mgr\":").append(m.mgr)
                            .append(",\"k\":").append(m.kind).append(",\"team\":").append(m.team).append(",\"img\":").append(m.img != null)
                            .append(",\"mu\":").append(chatMuted.contains(m.key)).append('}');
                }
            }
            json(out, isHead, 200, "{\"last\":" + last + ",\"online\":" + (activeCount(null) + 1) + ",\"gen\":" + chatGen + ",\"slow\":" + chatSlowSec + ",\"canMod\":" + mgr(s) + ",\"msgs\":" + sb.append(']') + "}");
            return true;
        }
        if (post && path.equals("/api/chat")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!sameOrigin(r)) { json(out, false, 403, err("bad origin")); return true; }
            String text = r.form.get("text");
            StringBuilder cl = new StringBuilder();
            if (text != null) for (int i = 0; i < text.length() && cl.length() < 300; i++) {
                char c = text.charAt(i);
                if (c >= 0x20 && c != 0x7f) cl.append(c);
            }
            String msg = cl.toString().trim();
            if (msg.length() == 0) { json(out, false, 400, err("Write something first")); return true; }
            if (!chatGate(s, out, true)) return true;
            synchronized (chat) { addChat(newMsg(s, msg, 0)); }
            json(out, false, 200, "{\"ok\":true}");
            return true;
        }
        if (post && path.equals("/api/chat/react")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!sameOrigin(r)) { json(out, false, 403, err("bad origin")); return true; }
            String e = r.form.get("e");
            boolean okE = false;
            for (String x : REACTIONS) if (x.equals(e)) okE = true;
            if (!okE) { json(out, false, 400, err("Unknown reaction")); return true; }
            if (!chatGate(s, out, false)) return true;
            synchronized (chat) { addChat(newMsg(s, e, 1)); }
            json(out, false, 200, "{\"ok\":true}");
            return true;
        }
        if (post && path.equals("/api/chat/img")) {
            Session s = auth(r, out, false);
            if (s == null) return false;
            if (!sameOrigin(r) || r.bodyLen < 0 || r.bodyLen > CHAT_IMG_MAX) { json(out, false, 413, err("The picture is too big")); return false; }
            byte[] b = new byte[(int) r.bodyLen];
            int o = 0;
            while (o < b.length) {
                int k = in.read(b, o, b.length - o);
                if (k < 0) return false;
                o += k;
            }
            if (b.length < 4 || (b[0] & 255) != 0xff || (b[1] & 255) != 0xd8 || (b[2] & 255) != 0xff) { json(out, false, 400, err("Only JPEG pictures")); return true; }
            if (!chatGate(s, out, true)) return true;
            synchronized (chat) {
                ChatMsg m = newMsg(s, "", 0);
                m.img = b;
                addChat(m);
            }
            json(out, false, 200, "{\"ok\":true}");
            return true;
        }
        if (get && path.equals("/api/chat/img")) {
            if (auth(r, out, isHead) == null) return true;
            long id = -1;
            try { id = Long.parseLong(r.q.get("id")); } catch (RuntimeException e) { }
            byte[] b = null;
            synchronized (chat) { for (ChatMsg m : chat) if (m.id == id) b = m.img; }
            if (b == null) { json(out, isHead, 404, err("gone")); return true; }
            send(out, isHead, 200, "image/jpeg", b, "Cache-Control: private, max-age=86400", "X-Content-Type-Options: nosniff");
            return true;
        }
        if (post && (path.equals("/api/chat/del") || path.equals("/api/chat/mute") || path.equals("/api/chat/slow"))) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!mgr(s) || !sameOrigin(r)) { json(out, false, 403, err("Only the host or a manager can do that")); return true; }
            if (path.equals("/api/chat/slow")) {
                try { setChatSlow(Integer.parseInt(r.form.get("s"))); } catch (RuntimeException e) { json(out, false, 400, err("bad value")); return true; }
                json(out, false, 200, "{\"ok\":true,\"slow\":" + chatSlowSec + "}");
                return true;
            }
            long id = -1;
            try { id = Long.parseLong(r.form.get("id")); } catch (RuntimeException e) { }
            boolean done = false;
            synchronized (chat) {
                for (int i = 0; i < chat.size(); i++) {
                    ChatMsg m = chat.get(i);
                    if (m.id != id) continue;
                    if (path.equals("/api/chat/del")) chat.remove(i);
                    else if (!m.host && !"host".equals(m.key)) {
                        if ("1".equals(r.form.get("on"))) chatMuted.add(m.key); else chatMuted.remove(m.key);
                    } else break;
                    done = true;
                    break;
                }
                if (done) chatGen++; // pages notice and reload the list, so removals and mutes show up
            }
            json(out, false, done ? 200 : 404, done ? "{\"ok\":true}" : err("Nothing to change"));
            return true;
        }
        if (post && path.equals("/api/chat/clear")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!adm(s) || !sameOrigin(r)) { json(out, false, 403, err("Only the host can clear the chat")); return true; }
            synchronized (chat) { chat.clear(); chatSeq = 0; }
            json(out, false, 200, "{\"ok\":true}");
            return true;
        }
        if (get && path.equals("/api/screen/stat")) {
            Session ss = auth(r, out, isHead);
            if (ss == null) return true;
            try { String qq = r.q.get("q"); if (qq != null) stream.want(ss.token, Integer.parseInt(qq)); } catch (NumberFormatException e) { }
            long st = stream.startedAt();
            json(out, isHead, 200, "{\"live\":" + stream.isLive() + ",\"since\":" + (st == 0 ? 0 : System.currentTimeMillis() - st)
                    + ",\"fps\":" + stream.fps() + ",\"age\":" + Math.min(stream.frameAge(), 600000L) + ",\"viewers\":" + stream.viewers() + ",\"audio\":" + stream.hasAudio()
                    + ",\"codec\":\"" + (stream.hasVideo() ? "h264" : stream.expectsVideo() ? "starting" : stream.isLive() ? "mjpeg" : "none") + "\",\"mime\":" + Util.q(stream.hasVideo() ? stream.videoMime() : "")
                    + ",\"w\":" + stream.videoWidth() + ",\"h\":" + stream.videoHeight() + ",\"kbps\":" + stream.kbps() + ",\"q\":" + stream.quality() + ",\"note\":" + Util.q(stream.note()) + "}");
            return true;
        }
        if (get && path.equals("/api/screen")) {
            if (authFiles(r, out, false) == null) return true;
            return streamVideo(out);
        }
        if (get && path.equals("/api/screen-video")) {
            if (authFiles(r, out, false) == null) return true;
            return streamH264(out);
        }
        if (post && path.equals("/api/screen/quality")) {
            Session s = auth(r, out, false);
            if (s == null) return true;
            if (!sameOrigin(r)) { json(out, false, 403, err("bad origin")); return true; }
            int q = 0;
            try { q = Integer.parseInt(r.form.get("q")); } catch (RuntimeException e) { json(out, false, 400, err("bad value")); return true; }
            stream.want(s.token, q);
            json(out, false, 200, "{\"ok\":true,\"q\":" + stream.quality() + "}");
            return true;
        }
        if (get && path.equals("/api/screen-audio")) {
            if (authFiles(r, out, false) == null) return true;
            return streamAudio(out);
        }
        if (post && path.equals("/api/remote")) {
            Session s = sessionOf(r);
            if (s == null || s.pending) { json(out, false, 401, err("Join first")); return true; }
            if (!sameOrigin(r)) { json(out, false, 403, err("bad origin")); return true; }
            if (!canRemote(s)) { json(out, false, 403, err("Ask the host to allow the TV remote for you")); return true; }
            if (!tvHere()) { json(out, false, 409, err("No TV is connected")); return true; }
            long now = System.currentTimeMillis();
            if (now - s.remoteWin > 1000) { s.remoteWin = now; s.remoteCnt = 0; }
            if (++s.remoteCnt > 12) { json(out, false, 429, err("Slow down a little")); return true; }
            String k = r.form.get("k");
            if (k == null || !REMOTE_KEYS.contains(k)) { json(out, false, 400, err("unknown key")); return true; }
            String t = k.equals("text") ? r.form.get("t") : null;
            if (k.equals("text") && (t == null || t.length() == 0 || t.length() > 80)) { json(out, false, 400, err("text 1 to 80 characters")); return true; }
            synchronized (remoteQ) {
                if (remoteQ.size() >= 50) remoteQ.remove(0);
                remoteQ.add("{\"k\":" + Util.q(k) + (t == null ? "" : ",\"t\":" + Util.q(t)) + "}");
                remoteQ.notifyAll();
            }
            json(out, false, 200, "{\"ok\":true}");
            return true;
        }
        if (get && path.equals("/api/host/pic")) { // the host's picture, for people who joined
            Session s = sessionOf(r);
            byte[] pic = cfg.hostPic;
            if (s == null || s.pending || pic == null) { json(out, isHead, 404, err("none")); return true; }
            send(out, isHead, 200, "image/png", pic, "Cache-Control: private, max-age=86400");
            return true;
        }
        if (get && path.equals("/api/remote/poll")) { // the TV asks here for what was pressed; the answer waits up to 20 s
            Session s = sessionOf(r);
            if (s == null || s.pending || !s.name.equals("LocalShare TV")) { json(out, false, 403, err("TV only")); return true; }
            tvSeen = System.currentTimeMillis();
            String body;
            synchronized (remoteQ) {
                long end = System.currentTimeMillis() + 20000;
                try {
                    while (remoteQ.isEmpty() && running) {
                        long left = end - System.currentTimeMillis();
                        if (left <= 0) break;
                        remoteQ.wait(left);
                    }
                } catch (InterruptedException ignored) {
                }
                body = "[" + join(remoteQ) + "]";
                remoteQ.clear();
            }
            tvSeen = System.currentTimeMillis();
            json(out, false, 200, body);
            return true;
        }
        if (get && path.equals("/ws")) return websocket(r, sock, in, out, false);
        if (get && path.equals("/wsp")) return websocket(r, sock, in, out, true);
        json(out, isHead, 404, err("not found"));
        return true;
    }

    private static String staticType(String n) {
        if (n.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (n.endsWith(".html")) return "text/html; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".ogg")) return "audio/ogg";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    private final ConcurrentHashMap<String, byte[]> gzAssets = new ConcurrentHashMap<String, byte[]>();

    /** Squeezes the page's own scripts and styles once (the 1 MB PDF engine becomes about 300 KB) so they load faster over Wi-Fi. */
    private byte[] gz(String name, byte[] d) throws IOException {
        byte[] z = gzAssets.get(name);
        if (z == null) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(d.length / 3 + 64);
            java.util.zip.GZIPOutputStream g = new java.util.zip.GZIPOutputStream(bo);
            g.write(d);
            g.close();
            z = bo.toByteArray();
            gzAssets.put(name, z);
        }
        return z;
    }

    private volatile byte[] indexVer;

    /** Puts a fingerprint of each file into its ?v= in the page, so an updated app is never shown with old cached scripts or styles. */
    private byte[] versioned(byte[] d) throws IOException {
        byte[] c = indexVer;
        if (c != null) return c;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(/static/([A-Za-z0-9._-]+))\\?v=\\d+").matcher(new String(d, java.nio.charset.Charset.forName("UTF-8")));
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            byte[] f = assets.get(m.group(2));
            String v = "0";
            if (f != null) {
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                crc.update(f);
                v = Long.toHexString(crc.getValue());
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(m.group(1) + "?v=" + v));
        }
        m.appendTail(sb);
        c = sb.toString().getBytes(java.nio.charset.Charset.forName("UTF-8"));
        indexVer = c;
        return c;
    }

    private boolean asset(OutputStream out, boolean isHead, String name, String ctype, String cache, boolean canGz) throws IOException {
        byte[] d = name.matches("[A-Za-z0-9._-]+") || name.matches("games(/[A-Za-z0-9_-][A-Za-z0-9._-]*)+") ? assets.get(name) : null;
        if (d == null) {
            json(out, isHead, 404, err("not found"));
            return true;
        }
        if (name.equals("index.html")) {
            d = versioned(d);
            // the page may only talk to this phone: nothing is loaded from, or sent to, any other site, and it cannot be framed or given a base tag
            send(out, isHead, 200, ctype, d, "Cache-Control: " + cache,
                "Content-Security-Policy: default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self'" + altSrc() + "; worker-src 'self' blob:; frame-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'self'",
                "Permissions-Policy: camera=(), microphone=(), geolocation=(), payment=()");
            return true;
        }
        if (canGz && d.length > 1024 && (ctype.startsWith("application/javascript") || ctype.startsWith("text/css") || ctype.startsWith("text/html"))) {
            send(out, isHead, 200, ctype, gz(name, d), "Cache-Control: " + cache, "Content-Encoding: gzip", "Vary: Accept-Encoding");
            return true;
        }
        send(out, isHead, 200, ctype, d, "Cache-Control: " + cache);
        return true;
    }

    /** Splits and validates a user path. Returns null when it tries to escape the shared folders. */
    private static List<String> segs(String p) {
        List<String> out = new ArrayList<String>();
        if (p == null) return out;
        for (String s : p.split("/")) {
            if (s.length() == 0) continue;
            if (s.startsWith(".") || s.indexOf('\\') >= 0 || s.indexOf('\0') >= 0) return null; // hidden files stay hidden
            out.add(s);
        }
        return out;
    }

    private static String pathStr(List<String> sg) {
        StringBuilder b = new StringBuilder();
        for (String x : sg) b.append(b.length() > 0 ? "/" : "").append(x);
        return b.toString();
    }

    private static List<String> child(List<String> dir, String name) {
        List<String> p = new ArrayList<String>(dir);
        p.add(name);
        return p;
    }

    private boolean list(Req r, Session s, OutputStream out, boolean isHead) throws IOException {
        List<String> sg = segs(r.q.get("path"));
        if (sg == null) {
            if (!s.host) cfg.log.add("alert", s.name, s.ip, "tried a path that escapes the shared folders: " + r.q.get("path"));
            json(out, isHead, 400, err("bad path"));
            return true;
        }
        if (!s.host && !isHead) cfg.log.add("folder", s.name, s.ip, sg.isEmpty() ? "/" : pathStr(sg));
        List<FileSource.Entry> es;
        try {
            es = fs.list(sg);
        } catch (IOException e) {
            es = null;
        }
        if (es == null) {
            json(out, isHead, 404, err("not found"));
            return true;
        }
        StringBuilder sb = new StringBuilder("{\"path\":").append(Util.q(pathStr(sg))).append(",\"entries\":[");
        boolean first = true;
        for (FileSource.Entry e : es) {
            if (e.name.startsWith(".")) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"n\":").append(Util.q(e.name)).append(",\"d\":").append(e.dir ? 1 : 0)
                    .append(",\"s\":").append(e.size).append(",\"m\":").append(e.mtime)
                    .append(",\"k\":").append(Util.q(e.dir ? "dir" : Util.kind(e.name))).append('}');
        }
        json(out, isHead, 200, sb.append("]}").toString());
        return true;
    }

    private static String ascii(String n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            b.append(c >= 0x20 && c < 0x7f && c != '"' && c != '\\' ? c : '_');
        }
        return b.toString();
    }

    private boolean file(Req r, Session s, OutputStream out, boolean isHead) throws IOException {
        List<String> sg = segs(r.q.get("path"));
        if (sg == null || sg.isEmpty()) {
            if (sg == null && !s.host) cfg.log.add("alert", s.name, s.ip, "tried a path that escapes the shared folders: " + r.q.get("path"));
            json(out, isHead, 400, err("bad path"));
            return true;
        }
        FileSource.Entry e;
        try {
            e = fs.stat(sg);
        } catch (IOException ex) {
            e = null;
        }
        if (e == null || e.dir) {
            json(out, isHead, 404, err("not found"));
            return true;
        }
        String name = e.name;
        String ext = Util.ext(name);
        String mime = Util.mime(name);
        // shared pages must never run as a page on this origin
        if (ext.equals("html") || ext.equals("htm") || ext.equals("svg") || ext.equals("xml")) mime = "text/plain; charset=utf-8";
        boolean dl = "1".equals(r.q.get("dl"));
        long size = e.size, start = 0, end = size - 1;
        boolean partial = false;
        String rg = r.h.get("range");
        if (rg != null && rg.startsWith("bytes=") && rg.indexOf(',') < 0) {
            String spec = rg.substring(6).trim();
            int dash = spec.indexOf('-');
            try {
                if (dash == 0) {
                    long n = Long.parseLong(spec.substring(1));
                    start = Math.max(0, size - n);
                } else if (dash > 0) {
                    start = Long.parseLong(spec.substring(0, dash));
                    if (dash < spec.length() - 1) end = Math.min(end, Long.parseLong(spec.substring(dash + 1)));
                }
                partial = true;
            } catch (NumberFormatException ex) {
                partial = false;
                start = 0;
                end = size - 1;
            }
            if (partial && (start > end || start >= size)) {
                head(out, 416, null, 0, "Content-Range: bytes */" + size);
                return true;
            }
        }
        long len = size == 0 ? 0 : end - start + 1;
        List<String> hdr = new ArrayList<String>();
        hdr.add("Accept-Ranges: bytes");
        hdr.add("Cache-Control: private, max-age=60");
        if (partial) hdr.add("Content-Range: bytes " + start + "-" + end + "/" + size);
        String enc = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        hdr.add("Content-Disposition: " + (dl ? "attachment" : "inline") + "; filename=\"" + ascii(name) + "\"; filename*=UTF-8''" + enc);
        if (!s.host && !isHead && (!partial || start == 0)) cfg.log.add(dl ? "download" : "view", s.name, s.ip, pathStr(sg));
        head(out, partial ? 206 : 200, dl ? "application/octet-stream" : mime, len, hdr.toArray(new String[0]));
        if (isHead || len == 0) return true;
        InputStream is;
        try {
            is = fs.open(sg, start);
        } catch (IOException ex) {
            return false; // headers are already sent; closing the connection is the only honest signal
        }
        try {
            // big reads while few transfers run (fast); smaller ones when many run at once (keeps RAM flat)
            byte[] buf = new byte[streams.incrementAndGet() <= 4 ? 262144 : 65536];
            long left = len;
            while (left > 0) {
                int n = is.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                fileOut.addAndGet(n);
                left -= n;
            }
            return left == 0;
        } finally {
            streams.decrementAndGet();
            try {
                is.close();
            } catch (IOException ignored) {
            }
        }
    }

    private boolean thumb(Req r, OutputStream out, boolean isHead) throws IOException {
        List<String> sg = segs(r.q.get("path"));
        if (sg == null || sg.isEmpty()) {
            json(out, isHead, 400, err("bad path"));
            return true;
        }
        FileSource.Entry e;
        try {
            e = fs.stat(sg);
        } catch (IOException ex) {
            e = null;
        }
        String kind = e == null ? "" : Util.kind(e.name);
        if (e == null || e.dir || !(kind.equals("image") || kind.equals("video") || kind.equals("pdf") || kind.equals("audio") || kind.equals("docx"))) {
            json(out, isHead, 404, err("no thumbnail"));
            return true;
        }
        int w = 320;
        try {
            w = Integer.parseInt(r.q.get("w"));
        } catch (RuntimeException ignored) {
        }
        w = Math.max(96, Math.min(640, w));
        String etag = "\"" + e.mtime + "-" + e.size + "-" + w + "\"";
        String cache = "Cache-Control: private, max-age=86400";
        if (etag.equals(r.h.get("if-none-match"))) {
            head(out, 304, null, 0, "ETag: " + etag, cache);
            return true;
        }
        String key = pathStr(sg) + "|" + w + "|" + e.mtime + "|" + e.size;
        byte[] jpg = thumbs.get(key);
        if (jpg == null) {
            try {
                if (!thumbSlots.tryAcquire(8, TimeUnit.SECONDS)) {
                    json(out, isHead, 503, err("busy"));
                    return true;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            try {
                jpg = fs.thumbnail(sg, w);
            } catch (IOException ex) {
                jpg = null;
            } catch (RuntimeException ex) {
                jpg = null;
            } finally {
                thumbSlots.release();
            }
            if (jpg != null) thumbs.put(key, jpg);
        }
        if (jpg == null) {
            json(out, isHead, 404, err("no thumbnail"));
            return true;
        }
        send(out, isHead, 200, "image/jpeg", jpg, "ETag: " + etag, cache);
        return true;
    }

    private boolean zip(Req r, Session s, OutputStream out) throws IOException {
        List<String> sg = segs(r.q.get("path"));
        if (sg == null) {
            json(out, false, 400, err("bad path"));
            return true;
        }
        FileSource.Entry e;
        try {
            e = fs.stat(sg);
        } catch (IOException ex) {
            e = null;
        }
        if (e == null || !e.dir) {
            json(out, false, 404, err("not found"));
            return true;
        }
        String nm = r.q.get("names"); // "a/b/c": zip only these items of the folder (multi-select)
        java.util.Set<String> only = nm == null || nm.length() == 0 ? null : new java.util.HashSet<String>(java.util.Arrays.asList(nm.split("/")));
        String fname = only != null ? "selection.zip" : (sg.isEmpty() ? "share" : sg.get(sg.size() - 1)) + ".zip";
        String enc = URLEncoder.encode(fname, "UTF-8").replace("+", "%20");
        // no Content-Length: the archive is streamed, and closing the connection marks the end
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Disposition: attachment; filename=\""
                + ascii(fname) + "\"; filename*=UTF-8''" + enc
                + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").getBytes(LATIN1));
        if (!s.host) cfg.log.add("zip", s.name, s.ip, sg.isEmpty() ? "(all folders)" : pathStr(sg));
        ZipOutputStream zo = new ZipOutputStream(out);
        zo.setLevel(1); // phones compress slowly and most media is already compressed
        try {
            addDir(zo, sg, "", 0, new int[1], only);
            zo.finish();
            out.flush();
        } catch (IOException ignored) {
            // the guest cancelled the download
        }
        return false;
    }

    private void addDir(ZipOutputStream zo, List<String> dir, String prefix, int depth, int[] count, java.util.Set<String> only) throws IOException {
        if (depth > 20) return;
        List<FileSource.Entry> es = fs.list(dir);
        if (es == null) return;
        byte[] buf = new byte[65536];
        for (FileSource.Entry e : es) {
            if (e.name.startsWith(".") || count[0] >= 20000 || (only != null && !only.contains(e.name))) continue;
            List<String> p = child(dir, e.name);
            if (e.dir) {
                addDir(zo, p, prefix + e.name + "/", depth + 1, count, null);
                continue;
            }
            InputStream is;
            try {
                is = fs.open(p, 0);
            } catch (IOException ex) {
                continue;
            }
            count[0]++;
            try {
                ZipEntry ze = new ZipEntry(prefix + e.name);
                if (e.mtime > 0) ze.setTime(e.mtime);
                zo.putNextEntry(ze);
                int n;
                while ((n = is.read(buf)) > 0) zo.write(buf, 0, n);
                zo.closeEntry();
            } finally {
                try {
                    is.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String cleanFileName(String n) {
        if (n == null) return null;
        n = n.trim();
        if (n.length() == 0 || n.length() > 150 || n.startsWith(".")) return null;
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '/' || c == '\\') return null;
        }
        return n;
    }

    private static String withSuffix(String name, int i) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) + " (" + i + ")" + name.substring(dot) : name + " (" + i + ")";
    }

    /** Returns true only when the request body was fully read, so the connection can be reused. */
    private boolean upload(Req r, Session s, InputStream in, OutputStream out, boolean accepted) throws IOException {
        if (!sameOrigin(r)) {
            json(out, false, 403, err("origin"));
            return false;
        }
        if (!accepted && !canUpload(s)) {
            json(out, false, 403, err("Uploads are turned off by the host"));
            return false;
        }
        List<String> dir = segs(r.q.get("path"));
        String name = cleanFileName(r.q.get("name"));
        if (dir == null || name == null) {
            json(out, false, 400, err("Bad file name"));
            return false;
        }
        if (dir.isEmpty()) {
            json(out, false, 400, err("Open a folder first"));
            return false;
        }
        if (r.bodyLen < 0) {
            json(out, false, 400, err("Length required"));
            return false;
        }
        long len = r.bodyLen;
        if (len > cfg.maxUploadBytes) {
            json(out, false, 413, err("File is too large"));
            return false;
        }
        FileSource.Entry d;
        try {
            d = fs.stat(dir);
        } catch (IOException ex) {
            d = null;
        }
        if (d == null || !d.dir) {
            json(out, false, 404, err("Folder not found"));
            return false;
        }
        String stored = name;
        for (int i = 1; fs.stat(child(dir, stored)) != null; i++) {
            if (i > 99) {
                json(out, false, 409, err("Too many files with that name"));
                return false;
            }
            stored = withSuffix(name, i);
        }
        OutputStream os;
        try {
            os = fs.create(dir, stored);
        } catch (IOException ex) {
            json(out, false, 500, err("Cannot write to this folder"));
            return false;
        }
        boolean complete = false;
        try {
            byte[] buf = new byte[65536];
            long left = len;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                os.write(buf, 0, n);
                left -= n;
            }
            complete = left == 0;
        } finally {
            try {
                os.close();
            } catch (IOException ignored) {
            }
            if (!complete) {
                try {
                    fs.delete(child(dir, stored));
                } catch (IOException ignored) {
                }
            }
        }
        if (!complete) return false;
        if (!s.host) cfg.log.add("upload", s.name, s.ip, pathStr(child(dir, stored)));
        json(out, false, 200, "{\"ok\":true,\"name\":" + Util.q(stored) + ",\"size\":" + len + "}");
        return true;
    }

    private boolean rename(Req r, Session s, OutputStream out) throws IOException {
        if (!sameOrigin(r)) {
            json(out, false, 403, err("origin"));
            return true;
        }
        if (!canRename(s)) {
            json(out, false, 403, err("Renaming is not allowed for this device"));
            return true;
        }
        List<String> sg = segs(r.form.get("path"));
        String name = cleanFileName(r.form.get("name"));
        if (sg == null || sg.size() < 2 || name == null) {
            json(out, false, 400, err("Bad file name"));
            return true;
        }
        FileSource.Entry e;
        try {
            e = fs.stat(sg);
        } catch (IOException ex) {
            e = null;
        }
        if (e == null) {
            json(out, false, 404, err("not found"));
            return true;
        }
        List<String> to = new ArrayList<String>(sg.subList(0, sg.size() - 1));
        to.add(name);
        boolean ok;
        try {
            if (name.equals(e.name)) {
                json(out, false, 200, "{\"ok\":true,\"name\":" + Util.q(name) + "}");
                return true;
            }
            if (fs.stat(to) != null) {
                json(out, false, 409, err("A file with that name already exists"));
                return true;
            }
            ok = fs.rename(sg, name);
        } catch (IOException ex) {
            ok = false;
        }
        if (!ok) {
            json(out, false, 500, err("Could not rename this"));
            return true;
        }
        if (!s.host) cfg.log.add("rename", s.name, s.ip, pathStr(sg) + " -> " + name);
        json(out, false, 200, "{\"ok\":true,\"name\":" + Util.q(name) + "}");
        return true;
    }

    /** Moves a file or folder into another folder of the same shared folder. */
    private boolean move(Req r, Session s, OutputStream out) throws IOException {
        if (!sameOrigin(r)) {
            json(out, false, 403, err("origin"));
            return true;
        }
        if (!canMove(s)) {
            json(out, false, 403, err("Moving is not allowed for this device"));
            return true;
        }
        List<String> sg = segs(r.form.get("path")), to = segs(r.form.get("to"));
        if (sg == null || to == null || sg.size() < 2 || to.isEmpty()) {
            json(out, false, 400, err("Pick a folder inside the same shared folder"));
            return true;
        }
        if (!sg.get(0).equals(to.get(0))) {
            json(out, false, 400, err("Files can only be moved inside the same shared folder"));
            return true;
        }
        FileSource.Entry e, d;
        try {
            e = fs.stat(sg);
            d = fs.stat(to);
        } catch (IOException ex) {
            e = d = null;
        }
        if (e == null || d == null) {
            json(out, false, 404, err("not found"));
            return true;
        }
        if (!d.dir) {
            json(out, false, 400, err("Pick a folder"));
            return true;
        }
        if (e.dir && to.size() >= sg.size() && to.subList(0, sg.size()).equals(sg)) {
            json(out, false, 400, err("A folder cannot be moved into itself"));
            return true;
        }
        List<String> parent = sg.subList(0, sg.size() - 1);
        if (parent.equals(to)) {
            json(out, false, 200, "{\"ok\":true}");
            return true;
        }
        boolean ok;
        try {
            if (fs.stat(child(to, e.name)) != null) {
                json(out, false, 409, err("There is already something with that name there"));
                return true;
            }
            ok = fs.move(sg, to);
        } catch (IOException ex) {
            ok = false;
        }
        if (!ok) {
            json(out, false, 500, err("Could not move this"));
            return true;
        }
        if (!s.host) cfg.log.add("move", s.name, s.ip, pathStr(sg) + " -> " + pathStr(to));
        json(out, false, 200, "{\"ok\":true}");
        return true;
    }

    private static final int MAX_EDIT_BYTES = 512 * 1024;

    /** Replaces the content of a small text file with the request body. */
    private boolean save(Req r, Session s, InputStream in, OutputStream out) throws IOException {
        if (!sameOrigin(r)) {
            json(out, false, 403, err("origin"));
            return false;
        }
        if (!canEdit(s)) {
            json(out, false, 403, err("Editing is not allowed for this device"));
            return false;
        }
        List<String> sg = segs(r.q.get("path"));
        if (sg == null || sg.size() < 2 || r.bodyLen < 0) {
            json(out, false, 400, err("bad request"));
            return false;
        }
        if (r.bodyLen > MAX_EDIT_BYTES) {
            json(out, false, 413, err("Text files up to 512 KB can be edited"));
            return false;
        }
        FileSource.Entry e;
        try {
            e = fs.stat(sg);
        } catch (IOException ex) {
            e = null;
        }
        if (e == null || e.dir || !"text".equals(Util.kind(e.name))) {
            json(out, false, e == null ? 404 : 400, err(e == null ? "not found" : "Only text files can be edited"));
            return false;
        }
        byte[] b = new byte[(int) r.bodyLen];
        int o = 0;
        while (o < b.length) {
            int k = in.read(b, o, b.length - o);
            if (k < 0) {
                json(out, false, 400, err("incomplete"));
                return false;
            }
            o += k;
        }
        try {
            OutputStream os = fs.overwrite(sg);
            try {
                os.write(b);
            } finally {
                os.close();
            }
        } catch (IOException ex) {
            json(out, false, 500, err("Could not save this file"));
            return true;
        }
        if (!s.host) cfg.log.add("edit", s.name, s.ip, pathStr(sg));
        json(out, false, 200, "{\"ok\":true,\"size\":" + b.length + "}");
        return true;
    }

    private static final int MAX_AVATAR_BYTES = 16 * 1024;
    private int avatarSeq;

    private static String imageType(byte[] b) {
        if (b.length > 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length > 3 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8 && (b[2] & 0xff) == 0xFF) return "image/jpeg";
        if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return null;
    }

    /** A guest's profile picture: one of the built-in cats and dogs (k=d1..d6) or a small uploaded image (k=c). */
    private boolean setAvatar(Req r, Session s, InputStream in, OutputStream out) throws IOException {
        if (!sameOrigin(r)) {
            json(out, false, 403, err("origin"));
            return false;
        }
        String k = r.q.get("k");
        if (k != null && k.matches("d[1-" + GameHub.DEFAULT_AVATARS + "]") && r.bodyLen <= 0) {
            s.avData = null;
            s.avKey = k;
            game.setAvatar(s.token, k);
            json(out, false, 200, "{\"ok\":true,\"key\":" + Util.q(k) + "}");
            return true;
        }
        if (!"c".equals(k) || r.bodyLen <= 0 || r.bodyLen > MAX_AVATAR_BYTES) {
            json(out, false, r.bodyLen > MAX_AVATAR_BYTES ? 413 : 400, err(r.bodyLen > MAX_AVATAR_BYTES ? "Picture is too big (16 KB at most after resizing)" : "bad request"));
            return false;
        }
        byte[] b = new byte[(int) r.bodyLen];
        int o = 0;
        while (o < b.length) {
            int n = in.read(b, o, b.length - o);
            if (n < 0) return false;
            o += n;
        }
        String type = imageType(b);
        if (type == null) {
            json(out, false, 415, err("Use a PNG, JPEG or WebP picture"));
            return true;
        }
        s.avData = b;
        s.avMime = type;
        String key = "c" + (++avatarSeq);
        s.avKey = key;
        game.setAvatar(s.token, key);
        json(out, false, 200, "{\"ok\":true,\"key\":" + Util.q(key) + "}");
        return true;
    }

    /** GET /api/avatar?id=<player id>: the uploaded picture of a connected guest. */
    private boolean avatar(Req r, OutputStream out, boolean isHead) throws IOException {
        String id = r.q.get("id");
        for (Session s : sessions.values()) {
            byte[] d = s.avData;
            if (s.id.equals(id) && d != null) {
                send(out, isHead, 200, s.avMime, d, "Cache-Control: private, max-age=3600");
                return true;
            }
        }
        json(out, isHead, 404, err("no picture"));
        return true;
    }

    /** Host-side (app): everyone in the arena as JSON, for the Game tab. */
    public String gameRoster() {
        return game == null ? "[]" : game.rosterJson();
    }

    /** Host-side (app): make a player a spectator, or let them play again. */
    public boolean setSpectator(String id, boolean on) {
        boolean ok = game != null && id != null && game.setSpectator(id, on);
        if (ok) cfg.log.add("spectate", "Host", "", on ? "spectator on" : "spectator off");
        return ok;
    }

    /** Host-side: give a super power to one player or to everyone ("all"). Only the host can call this. */
    public int grantPower(String id, String power) {
        if (power == null) return 0;
        cfg.log.add("power", "Host", "", power + (id == null || id.equals("all") ? " to everyone" : ""));
        return game == null ? 0 : game.grant(id, power);
    }

    private boolean delete(Req r, Session s, OutputStream out) throws IOException {
        if (!sameOrigin(r)) {
            json(out, false, 403, err("origin"));
            return true;
        }
        if (!canDelete(s)) {
            json(out, false, 403, err("Deleting is turned off by the host"));
            return true;
        }
        String p = r.form.get("path");
        List<String> sg = segs(p == null ? r.q.get("path") : p);
        if (sg == null || sg.isEmpty()) {
            json(out, false, 400, err("bad path"));
            return true;
        }
        FileSource.Entry e;
        try {
            e = fs.stat(sg);
        } catch (IOException ex) {
            e = null;
        }
        if (e == null) {
            json(out, false, 404, err("not found"));
            return true;
        }
        if (sg.size() < 2) {
            json(out, false, 400, err("A shared folder can only be removed from the app"));
            return true;
        }
        if (e.dir && !"1".equals(r.form.get("recursive"))) {
            json(out, false, 400, err("Confirm deleting the folder and everything in it"));
            return true;
        }
        boolean ok;
        try {
            ok = fs.delete(sg);
        } catch (IOException ex) {
            ok = false;
        }
        if (!ok) {
            json(out, false, 500, err("Could not delete this"));
            return true;
        }
        cfg.log.add("delete", s.name, s.ip, pathStr(sg));
        json(out, false, 200, "{\"ok\":true}");
        return true;
    }

    private int pendingCount() {
        long now = System.currentTimeMillis();
        int n = 0;
        for (Session s : sessions.values()) if (s.pending && now - s.lastSeen < ACTIVE_MS) n++;
        return n;
    }

    private String requestsJson() {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder("[");
        for (Session s : sessions.values()) {
            if (!s.pending || now - s.lastSeen >= ACTIVE_MS) continue;
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":").append(Util.q(s.id)).append(",\"name\":").append(Util.q(s.name)).append(",\"ip\":").append(Util.q(s.ip)).append('}');
        }
        return sb.append(']').toString();
    }

    /** Host or manager lets a waiting device in (or turns it away). False when the room is full. */
    public boolean approve(String id, boolean allow) {
        if (id == null) return true;
        for (Session s : sessions.values()) {
            if (!s.id.equals(id) || !s.pending) continue;
            if (!allow) {
                cfg.log.add("denied", s.name, s.ip, "not let in");
                drop(s);
                return true;
            }
            if (activeCount(null) >= cfg.maxClients) return false;
            String key = ServerConfig.permKey(s.device, s.ip);
            s.pending = false;
            s.lastSeen = System.currentTimeMillis();
            cfg.log.add("join", s.name, s.ip, "");
            cfg.setPerms(key, cfg.perms(key) | ServerConfig.P_TRUSTED);
        }
        return true;
    }

    /** Host-side: share the host's authority with one connected device (or take it back). */
    public void setManager(String id, boolean on) {
        for (Session s : sessions.values()) {
            if (!s.id.equals(id) || s.host) continue;
            String key = ServerConfig.permKey(s.device, s.ip);
            int p = cfg.perms(key);
            cfg.setPerms(key, on ? p | ServerConfig.P_MANAGER | ServerConfig.P_TRUSTED : p & ~ServerConfig.P_MANAGER);
            cfg.log.add(on ? "manager" : "unmanager", s.name, s.ip, "");
        }
    }

    public StreamHub stream() {
        return stream;
    }

    /** What the web page's Stop button should do on the phone (stops the capture service). */
    public void setOnStopStream(Runnable r) {
        onStopStream = r;
    }

    private boolean streamVideo(OutputStream out) throws IOException {
        if (!stream.isLive()) {
            json(out, false, 404, err("Nobody is sharing a screen right now"));
            return false;
        }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=lsframe\r\nCache-Control: no-store\r\nPragma: no-cache\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").getBytes(LATIN1));
        out.flush();
        stream.viewerDelta(1);
        try {
            long[] last = {-1};
            while (running && stream.isLive()) {
                byte[] f = stream.nextFrame(last, 3000);
                if (f == null) {
                    if (!stream.isLive()) break;
                    continue;
                }
                out.write(("--lsframe\r\nContent-Type: image/jpeg\r\nContent-Length: " + f.length + "\r\n\r\n").getBytes(LATIN1));
                out.write(f);
                out.write(CRLF);
                out.flush();
            }
        } catch (InterruptedException ignored) {
        } finally {
            stream.viewerDelta(-1);
        }
        return false;
    }

    /** The hardware-encoded screen: the init segment, then fragments from the newest keyframe, until the share (or its resolution) changes. */
    private boolean streamH264(OutputStream out) throws IOException {
        byte[] init = stream.videoInit();
        if (!stream.isLive() || init == null) {
            json(out, false, 404, err("Nobody is sharing a screen right now"));
            return false;
        }
        long epoch = stream.videoEpoch();
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").getBytes(LATIN1));
        out.write(init);
        out.flush();
        stream.viewerDelta(1);
        try {
            long[] cur = {-1};
            while (running && stream.isLive() && stream.videoEpoch() == epoch) {
                byte[] f = stream.nextVideo(cur, 3000);
                if (f == null) continue;
                if (f.length == 0) break;
                long t0 = System.nanoTime();
                out.write(f);
                out.flush();
                if ((System.nanoTime() - t0) / 1000000L > 150) stream.noteSlow(); // a slow reader: ask the phone for less data
            }
        } catch (InterruptedException ignored) {
        } finally {
            stream.viewerDelta(-1);
        }
        return false;
    }

    private boolean streamAudio(OutputStream out) throws IOException {
        if (!stream.isLive()) {
            json(out, false, 404, err("Nobody is sharing a screen right now"));
            return false;
        }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nCache-Control: no-store\r\nX-Rate: " + stream.audioRate() + "\r\nX-Channels: " + stream.audioChannels()
                + "\r\nAccess-Control-Expose-Headers: X-Rate, X-Channels\r\nConnection: close\r\n\r\n").getBytes(LATIN1));
        out.flush();
        try {
            long[] cur = {-1};
            while (running && stream.isLive()) {
                byte[] c = stream.nextAudio(cur, 3000);
                if (c == null) continue;
                if (c.length == 0) break;
                out.write(c);
                out.flush();
            }
        } catch (InterruptedException ignored) {
        }
        return false;
    }

    private static final byte[] CRLF = {13, 10};

    private boolean websocket(Req r, Socket sock, InputStream in, OutputStream out, boolean arcade) throws IOException {
        String up = r.h.get("upgrade");
        String key = r.h.get("sec-websocket-key");
        if (up == null || !up.equalsIgnoreCase("websocket") || key == null) {
            json(out, false, 400, err("websocket expected"));
            return false;
        }
        // the cookie authenticates the socket, so another site's page must not be able to open it
        if (!sameOrigin(r)) {
            json(out, false, 403, err("origin"));
            return false;
        }
        Session s = auth(r, out, false);
        if (s == null) return false;
        String acc;
        try {
            acc = Util.b64(MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).getBytes(LATIN1)));
        } catch (Exception e) {
            throw new IOException(e);
        }
        if (arcade && !(cfg.gameEnabled || gameOnly(s))) {
            json(out, false, 403, err("games are off"));
            return false;
        }
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + acc + "\r\n\r\n").getBytes(LATIN1));
        out.flush();
        if (arcade) party.run(s.id, s.name, sock, in, out); else game.run(s.token, s.id, s.name, s.avKey, sock, in, out);
        return false;
    }
}
