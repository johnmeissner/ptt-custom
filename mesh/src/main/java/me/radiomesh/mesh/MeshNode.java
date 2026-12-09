package me.radiomesh.mesh;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/**
 * One phone's place in the mesh: links (coordination server, LAN, direct), routing and
 * relaying, presence, encrypted talkgroup/private voice streams and messages.
 *
 * <p>Battery: while nothing is happening the node holds one idle WebSocket to the nearest
 * server, which sends the keepalive pings; the node itself only runs housekeeping timers that
 * simply fire late while the phone sleeps. Nothing here needs a wake lock.
 *
 * <p>All state is touched on one thread ("mesh-core"); I/O threads hand work to it.
 */
public final class MeshNode {
    public static final int DEFAULT_UDP_PORT = 7480;
    static final long LAN_LINK_TTL = 12 * 60 * 1000L;
    static final long DIRECT_LINK_TTL = 45 * 1000L;
    static final long BEACON_INTERVAL = 5 * 60 * 1000L;
    static final long REANNOUNCE_INTERVAL = 30 * 60 * 1000L;
    static final long RELAY_HEARD_TTL = 15 * 60 * 1000L;
    static final long PEER_FORGET = 48 * 60 * 60 * 1000L;
    static final long RX_TIMEOUT = 1500;
    static final long PRIVATE_ACTIVE_MS = 60 * 1000L;

    public enum ServerState {NONE, CONNECTING, ONLINE, RECONNECTING}

    /** Callbacks to the app, on the mesh thread (keep them short; post to the UI thread). */
    public interface Listener {
        default void onStateChanged() {
        }

        default void onPeersChanged() {
        }

        default void onRxStart(RxStream s) {
        }

        default void onRxAudio(RxStream s, int seq, byte[] payload) {
        }

        default void onRxEnd(RxStream s) {
        }

        default void onMessage(Message m) {
        }

        /** Servers learned from the federation (the app may keep them for next time). */
        default void onServersLearned(List<String> urls) {
        }

        /** Prekeys rotated: persist {@link Identity#serialize()}. */
        default void onIdentityChanged() {
        }

        default void log(String msg) {
        }
    }

    /** Who a transmission or message goes to. */
    public static final class Target {
        public final Keys.Talkgroup talkgroup;
        public final byte[] node;

        private Target(Keys.Talkgroup tg, byte[] node) {
            this.talkgroup = tg;
            this.node = node;
        }

        public static Target talkgroup(Keys.Talkgroup tg) {
            return new Target(tg, null);
        }

        public static Target peer(byte[] node) {
            return new Target(null, node);
        }

        public boolean isPrivate() {
            return node != null;
        }

        byte[] dst() {
            return node != null ? node : talkgroup.tag;
        }
    }

    /** An incoming transmission. */
    public static final class RxStream {
        public final String id;
        public final byte[] from;
        public final String fromName;
        /** null for a private call. */
        public final Keys.Talkgroup talkgroup;
        public final int codec, sampleRate, frameMs;
        final byte[] streamId;
        final byte[] key;
        long lastRx = System.currentTimeMillis();
        int lastSeq = -1;
        final Set<Integer> seen = new HashSet<>();
        boolean ended;

        RxStream(byte[] streamId, byte[] from, String name, Keys.Talkgroup tg, byte[] key, int codec, int rate, int ms) {
            this.streamId = streamId;
            this.id = Bytes.hex(streamId);
            this.from = from;
            this.fromName = name;
            this.talkgroup = tg;
            this.key = key;
            this.codec = codec;
            this.sampleRate = rate;
            this.frameMs = ms;
        }

        public boolean isPrivate() {
            return talkgroup == null;
        }
    }

    /** A received message. */
    public static final class Message {
        public final byte[] from;
        public final String fromName;
        public final Keys.Talkgroup talkgroup;
        public final byte[] payload;
        public final long sentAt;

        Message(byte[] from, String fromName, Keys.Talkgroup tg, byte[] payload, long sentAt) {
            this.from = from;
            this.fromName = fromName;
            this.talkgroup = tg;
            this.payload = payload;
            this.sentAt = sentAt;
        }
    }

    public enum TxResult {OK, NO_LISTENERS, OFFLINE}

    /** An outgoing transmission. Call {@link #send} per audio packet and {@link #end} once. */
    public final class TxStream {
        public final Target target;
        final byte[] streamId = Crypto.random(8);
        final byte[] key = Crypto.random(32);
        private int seq;
        private boolean ended;
        List<Frame> keyFrames = Collections.emptyList();
        public volatile int recipients;

        TxStream(Target t) {
            this.target = t;
        }

        /** Encrypts and sends one packet of encoded audio (any thread). */
        public void send(byte[] payload) {
            post(() -> sendVoice(this, payload, false));
        }

        public void end() {
            post(() -> {
                if (ended) return;
                sendVoice(this, new byte[0], true);
                ended = true;
                Crypto.wipe(key);
                if (mTx == this) mTx = null;
            });
        }
    }

    // ------------------------------------------------------------------ state

    private final Curve curve;
    private final Identity id;
    private volatile MeshConfig cfg;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mesh-core");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Peer> peers = new HashMap<>();
    private final Set<String> serverPresent = new HashSet<>();
    /** Node hex -> ID of the server it's connected to (from the server; guarded by serverPresent). */
    private final Map<String, String> serverWhere = new HashMap<>();
    private final LinkedHashMap<String, Long> seen = new LinkedHashMap<String, Long>(1024, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> e) {
            return size() > 8192;
        }
    };
    private final Map<String, RxStream> rx = new HashMap<>();
    private final Map<String, List<Frame>> earlyVoice = new HashMap<>();
    private final Map<String, Long> earlyAt = new HashMap<>();
    private final Map<String, Long> openedMessages = new HashMap<>();
    private final Map<String, Long> privateActive = new HashMap<>();
    private final Map<String, byte[]> stunWaiting = new HashMap<>();
    private final List<ServerConfig> learned = new ArrayList<>();
    private UdpTransport udp;
    private ServerLink server;
    private ServerState serverState = ServerState.NONE;
    private String serverError;
    private List<ServerConfig> tryOrder = new ArrayList<>();
    private int tryIndex;
    private int failures;
    private ScheduledFuture<?> reconnect;
    private ScheduledFuture<?> rxTimer;
    private TxStream mTx;
    private long lastBeacon, lastAnnounce, lastReannounceRequest;
    private InetSocketAddress reflexive;
    private long reflexiveAt;
    private volatile boolean running;

    public MeshNode(Curve curve, Identity id, MeshConfig cfg) {
        this.curve = curve;
        this.id = id;
        this.cfg = cfg;
        id.setRetentionMs(cfg.prekeyRetentionMs);
    }

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public Identity identity() {
        return id;
    }

    public MeshConfig config() {
        return cfg;
    }

    void post(Runnable r) {
        if (!running) return;
        try {
            exec.execute(() -> {
                try {
                    r.run();
                } catch (RuntimeException e) {
                    log("error: " + e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void schedule(Runnable r, long delayMs) {
        if (!running) return;
        try {
            exec.schedule(() -> {
                try {
                    r.run();
                } catch (RuntimeException e) {
                    log("error: " + e);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void log(String s) {
        for (Listener l : listeners) l.log(s);
    }

    private void stateChanged() {
        for (Listener l : listeners) l.onStateChanged();
    }

    private void peersChanged() {
        for (Listener l : listeners) l.onPeersChanged();
    }

    // ------------------------------------------------------------------ lifecycle

    public void start() {
        running = true;
        post(() -> {
            udp = new UdpTransport(curve, id, cfg.mesh, udpCallback);
            try {
                udp.start(cfg.udpPort);
                log("udp port " + udp.port());
            } catch (IOException e) {
                log("udp unavailable: " + e.getMessage());
                udp = null;
            }
            connectServers(true);
            discover();
            exec.scheduleWithFixedDelay(() -> post(this::housekeeping), 60, 60, TimeUnit.SECONDS);
        });
    }

    public void stop() {
        post(() -> {
            if (server != null) server.stop();
            server = null;
            if (udp != null) udp.stop();
            serverState = ServerState.NONE;
            running = false;
            exec.shutdownNow();
            stateChanged();
        });
    }

    /** Applies new settings (name, talkgroups, servers). The mesh key can't change: restart. */
    public void reconfigure(MeshConfig c) {
        post(() -> {
            boolean serversChanged = !c.servers.equals(cfg.servers);
            cfg = c;
            id.setRetentionMs(c.prekeyRetentionMs);
            if (serversChanged) {
                if (server != null) server.stop();
                server = null;
                failures = 0;
                connectServers(true);
            } else if (server != null && server.isUp()) {
                server.subscribe(listenTags());
            }
            announce();
            stateChanged();
            peersChanged();
        });
    }

    /** The network changed (Wi-Fi/mobile switch): reconnect now and look for LAN phones. */
    public void onNetworkChanged() {
        post(() -> {
            reflexive = null;
            if (server == null || !server.isUp()) {
                failures = 0;
                connectServers(true);
            }
            discover();
        });
    }

    /** The phone woke up / screen came on: catch up on anything that slept. */
    public void onWake() {
        post(() -> {
            housekeeping();
            if (cfg.lanDiscovery && System.currentTimeMillis() - lastBeacon > 60000) discover();
        });
    }

    // ------------------------------------------------------------------ queries (any thread)

    public ServerState serverState() {
        return serverState;
    }

    public String serverName() {
        ServerLink s = server;
        return s == null ? null : s.config.name;
    }

    public String serverError() {
        return serverError;
    }

    public int linkCount() {
        UdpTransport u = udp;
        return u == null ? 0 : u.links().size();
    }

    /** True if the server or at least one direct link is up. */
    public boolean isConnected() {
        return serverState == ServerState.ONLINE || linkCount() > 0;
    }

    public synchronized List<Peer> peers() {
        List<Peer> out = new ArrayList<>();
        synchronized (peers) {
            for (Peer p : peers.values()) out.add(p.copy());
        }
        out.sort((a, b) -> a.displayName().compareToIgnoreCase(b.displayName()));
        return out;
    }

    public List<Peer> peersIn(Keys.Talkgroup tg) {
        List<Peer> out = new ArrayList<>();
        for (Peer p : peers()) if (p.inTalkgroup(tg.tag)) out.add(p);
        return out;
    }

    public Peer peer(byte[] node) {
        synchronized (peers) {
            Peer p = peers.get(Bytes.hex(node));
            return p == null ? null : p.copy();
        }
    }

    public List<ServerConfig> learnedServers() {
        synchronized (learned) {
            return new ArrayList<>(learned);
        }
    }

    // ------------------------------------------------------------------ servers

    private void connectServers(boolean probe) {
        List<ServerConfig> all = new ArrayList<>(cfg.servers);
        if (cfg.useLearnedServers) {
            synchronized (learned) {
                for (ServerConfig s : learned) if (!all.contains(s)) all.add(s);
            }
        }
        if (reconnect != null) reconnect.cancel(false);
        if (all.isEmpty()) {
            serverState = ServerState.NONE;
            stateChanged();
            return;
        }
        serverState = failures == 0 ? ServerState.CONNECTING : ServerState.RECONNECTING;
        stateChanged();
        if (probe && all.size() > 1) {
            List<ServerConfig> list = all;
            Thread t = new Thread(() -> {
                List<ServerConfig> ordered = rankByLatency(list);
                post(() -> {
                    tryOrder = ordered;
                    tryIndex = 0;
                    openServer();
                });
            }, "mesh-probe");
            t.setDaemon(true);
            t.start();
        } else {
            tryOrder = all;
            tryIndex = 0;
            openServer();
        }
    }

    /** Describes the "federated"/"federation_known" counts of a /v1/ping reply, or "" if absent. */
    static String federationLine(String json) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"federated\"\\s*:\\s*(\\d+)").matcher(json);
        if (!m.find()) return "• Federation: off on this server (no FED_SECRET)\n";
        int linked = Integer.parseInt(m.group(1));
        java.util.regex.Matcher k = java.util.regex.Pattern.compile("\"federation_known\"\\s*:\\s*(\\d+)").matcher(json);
        int known = k.find() ? Integer.parseInt(k.group(1)) : linked;
        if (known == 0) return "• Federation: on, but no other servers configured or connected yet\n";
        if (linked < known) {
            return (linked == 0 ? "✗" : "•") + " Federation: linked with " + linked + " of " + known
                    + " known servers; the server's log and /v1/stats say why the rest can't be reached\n";
        }
        return "✓ Federation: linked with " + linked + (linked == 1 ? " other server\n" : " other servers\n");
    }

    /** Times GET /v1/ping on every server in parallel; unreachable ones go last. */
    static List<ServerConfig> rankByLatency(List<ServerConfig> servers) {
        long[] rtt = new long[servers.size()];
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < servers.size(); i++) {
            final int idx = i;
            rtt[i] = Long.MAX_VALUE;
            Thread t = new Thread(() -> rtt[idx] = ping(servers.get(idx)), "mesh-ping");
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        for (Thread t : threads) {
            try {
                t.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < servers.size(); i++) idx.add(i);
        idx.sort((a, b) -> Long.compare(rtt[a], rtt[b]));
        List<ServerConfig> out = new ArrayList<>();
        for (int i : idx) out.add(servers.get(i));
        return out;
    }

    static long ping(ServerConfig s) {
        long start = System.nanoTime();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) s.pingUri().toURL().openConnection();
            if (c instanceof HttpsURLConnection && !s.pinSha256.isEmpty()) {
                ((HttpsURLConnection) c).setSSLSocketFactory(WsClient.socketFactory(s.pinSha256));
                ((HttpsURLConnection) c).setHostnameVerifier((h, sess) -> true); // pinned cert decides
            }
            c.setConnectTimeout(3000);
            c.setReadTimeout(3000);
            c.setUseCaches(false);
            if (c.getResponseCode() != 200) return Long.MAX_VALUE;
            c.getInputStream().close();
            return System.nanoTime() - start;
        } catch (IOException | RuntimeException e) {
            return Long.MAX_VALUE;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * Step-by-step check of a coordination server for the "Test connection" button: DNS, TCP,
     * HTTPS (/v1/ping) and the WebSocket handshake. Blocking; call off the main thread.
     */
    public static String diagnose(ServerConfig s) {
        StringBuilder r = new StringBuilder();
        URI ws = s.wsUri();
        String host = ws.getHost();
        boolean tls = "wss".equals(ws.getScheme());
        int port = ws.getPort() > 0 ? ws.getPort() : (tls ? 443 : 80);
        r.append(s.url).append("\n\n");
        InetAddress[] addrs;
        try {
            addrs = InetAddress.getAllByName(host);
            StringBuilder a = new StringBuilder();
            for (InetAddress x : addrs) a.append(a.length() == 0 ? "" : ", ").append(x.getHostAddress());
            r.append("✓ DNS: ").append(host).append(" → ").append(a).append('\n');
        } catch (IOException e) {
            return r.append("✗ DNS: can't resolve ").append(host).append(" (").append(e.getMessage()).append(')').toString();
        }
        try (java.net.Socket sock = new java.net.Socket()) {
            sock.connect(new InetSocketAddress(addrs[0], port), 5000);
            r.append("✓ TCP: port ").append(port).append(" open\n");
        } catch (IOException e) {
            return r.append("✗ TCP: can't connect to ").append(addrs[0].getHostAddress()).append(':').append(port)
                    .append(" (").append(e.getMessage()).append(")\nIs the server running, and the port open in the firewall / forwarded?").toString();
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) s.pingUri().toURL().openConnection();
            if (c instanceof HttpsURLConnection && !s.pinSha256.isEmpty()) {
                ((HttpsURLConnection) c).setSSLSocketFactory(WsClient.socketFactory(s.pinSha256));
                ((HttpsURLConnection) c).setHostnameVerifier((h, sess) -> true);
            }
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            int code = c.getResponseCode();
            if (code == 200) {
                r.append(tls ? "✓ HTTPS: certificate trusted, /v1/ping OK\n" : "✓ HTTP: /v1/ping OK\n");
                String body;
                try (java.io.InputStream in = c.getInputStream()) {
                    body = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
                r.append(federationLine(body));
            } else {
                r.append("✗ HTTP ").append(code).append(" from /v1/ping: this doesn't look like a PTT coordination server")
                        .append(" (wrong port, or a reverse proxy in front that doesn't forward to it?)\n");
            }
        } catch (javax.net.ssl.SSLException e) {
            return r.append("✗ TLS: ").append(e.getMessage()).append("\nThe certificate isn't trusted or doesn't match ")
                    .append(host).append(". Use a CA-signed certificate (Let's Encrypt), or enter its SHA-256 in the server's")
                    .append(" \"certificate SHA-256\" field.").toString();
        } catch (IOException e) {
            return r.append("✗ HTTP: ").append(e.getMessage()).toString();
        } finally {
            if (c != null) c.disconnect();
        }
        try {
            WsClient w = WsClient.connect(ws, s.pinSha256, 8000);
            try {
                byte[] m = w.read();
                if (m.length > 0 && (m[0] & 0xFF) == ServerLink.S_CHALLENGE) {
                    Bytes.Reader rd = new Bytes.Reader(m, 33, m.length - 33);
                    int ping = rd.u16();
                    String id = rd.str8();
                    r.append("✓ WebSocket: connected to \"").append(id).append("\" (keepalive every ").append(ping).append(" s)\n");
                } else {
                    r.append("✗ WebSocket: unexpected reply\n");
                }
            } finally {
                w.close();
            }
        } catch (IOException | MeshException e) {
            return r.append("✗ WebSocket: ").append(e.getMessage())
                    .append("\nIf a reverse proxy is in front, it must pass WebSocket upgrades on /v1/ws.").toString();
        }
        if (!s.token.isEmpty()) r.append("(An access token is set; it's checked when the radio connects.)\n");
        return r.append("\nThe server is reachable.").toString();
    }

    private void openServer() {
        if (!running) return;
        if (tryOrder.isEmpty()) return;
        ServerConfig sc = tryOrder.get(tryIndex % tryOrder.size());
        log("connecting to " + sc.url);
        server = new ServerLink(sc, id, cfg.mesh, serverCallback);
        server.start();
    }

    private void scheduleReconnect() {
        if (!running) return;
        failures++;
        // Next server right away; once every server failed, back off: 2, 5, 10, 30, 60 s.
        tryIndex++;
        long delay;
        if (tryIndex < tryOrder.size()) {
            delay = 300;
        } else {
            tryIndex = 0;
            int round = failures / Math.max(1, tryOrder.size());
            long[] steps = {2000, 5000, 10000, 30000, 60000};
            delay = steps[Math.min(round, steps.length - 1)];
        }
        serverState = ServerState.RECONNECTING;
        stateChanged();
        if (reconnect != null) reconnect.cancel(false);
        boolean reprobe = tryIndex == 0;
        reconnect = exec.schedule(() -> post(() -> {
            if (server != null && server.isUp()) return;
            if (reprobe) connectServers(true);
            else openServer();
        }), delay, TimeUnit.MILLISECONDS);
    }

    private final ServerLink.Callback serverCallback = new ServerLink.Callback() {
        @Override
        public void onServerUp(ServerLink link) {
            post(() -> {
                if (link != server) {
                    link.stop();
                    return;
                }
                failures = 0;
                serverError = null;
                serverState = ServerState.ONLINE;
                log("online via " + link.config.name + " (" + link.serverId + ")");
                link.subscribe(listenTags());
                announce();
                stateChanged();
            });
        }

        @Override
        public void onServerDown(ServerLink link, String reason, boolean fatal) {
            post(() -> {
                if (link != server) return;
                server = null;
                serverError = reason;
                log("server " + link.config.name + " down: " + reason);
                synchronized (serverPresent) {
                    serverPresent.clear();
                    serverWhere.clear();
                }
                refreshVia();
                scheduleReconnect();
            });
        }

        @Override
        public void onServerFrame(ServerLink link, byte[] frame) {
            post(() -> {
                if (link == server) onFrame(frame, link);
            });
        }

        @Override
        public void onPresence(ServerLink link, List<byte[]> nodes, boolean snapshot, boolean joined) {
            post(() -> {
                if (link != server) return;
                synchronized (serverPresent) {
                    if (snapshot) {
                        serverPresent.clear();
                        serverWhere.clear();
                    }
                    for (byte[] n : nodes) {
                        if (joined) serverPresent.add(Bytes.hex(n));
                        else {
                            serverPresent.remove(Bytes.hex(n));
                            serverWhere.remove(Bytes.hex(n));
                        }
                    }
                }
                refreshVia();
            });
        }

        @Override
        public void onWhere(ServerLink link, Map<String, String> where) {
            post(() -> {
                if (link != server) return;
                synchronized (serverPresent) {
                    serverWhere.putAll(where);
                }
                refreshVia();
            });
        }

        @Override
        public void onServers(ServerLink link, List<String> urls) {
            post(() -> {
                List<String> added = new ArrayList<>();
                synchronized (learned) {
                    for (String u : urls) {
                        ServerConfig s = new ServerConfig(u, null, link.config.token, null, true);
                        if (s.url.isEmpty() || cfg.servers.contains(s) || learned.contains(s)) continue;
                        learned.add(s);
                        added.add(s.url);
                    }
                }
                if (!added.isEmpty()) for (Listener l : listeners) l.onServersLearned(added);
            });
        }
    };

    private volatile List<byte[]> listening;

    /**
     * Which talkgroups the server should send voice for (default: all of them). Listening to
     * just the current talkgroup saves data and battery; the phone still announces membership
     * of every talkgroup, so senders keep encrypting for it.
     */
    public void setListening(List<Keys.Talkgroup> tgs) {
        List<byte[]> t = new ArrayList<>();
        for (Keys.Talkgroup g : tgs) t.add(g.tag);
        post(() -> {
            listening = t;
            if (server != null && server.isUp()) server.subscribe(t);
        });
    }

    private List<byte[]> listenTags() {
        List<byte[]> l = listening;
        return l != null ? l : tags();
    }

    private List<byte[]> tags() {
        List<byte[]> t = new ArrayList<>();
        for (Keys.Talkgroup g : cfg.talkgroups) t.add(g.tag);
        return t;
    }

    // ------------------------------------------------------------------ UDP links

    private volatile boolean interactive = true;
    private boolean isolatedRetry;
    static final long ISOLATED_BEACON_INTERVAL = 30 * 1000L;

    /**
     * Screen on (true) or off. While on and nobody is reachable (no server, no links), the node
     * looks for LAN phones every 30 s instead of every 5 minutes.
     */
    public void setInteractive(boolean on) {
        interactive = on;
        if (on) post(this::discoverIfIsolated);
    }

    private boolean isolated() {
        return !serverUp() && (udp == null || udp.links().isEmpty());
    }

    private void discoverIfIsolated() {
        isolatedRetry = false;
        if (running && interactive && isolated() && System.currentTimeMillis() - lastBeacon >= ISOLATED_BEACON_INTERVAL - 1000) {
            discover();
        } else if (running && interactive && isolated()) {
            scheduleIsolatedRetry();
        }
    }

    private void scheduleIsolatedRetry() {
        if (isolatedRetry) return;
        isolatedRetry = true;
        schedule(this::discoverIfIsolated, ISOLATED_BEACON_INTERVAL);
    }

    private void discover() {
        if (udp == null) return;
        lastBeacon = System.currentTimeMillis();
        if (interactive && isolated()) scheduleIsolatedRetry();
        if (cfg.lanDiscovery) udp.beacon();
        helloStaticPeers();
        // The other side may not be listening yet (both just started, network still settling):
        // try again shortly, then leave it to the per-minute housekeeping.
        for (long d : new long[]{2000, 8000, 30000}) schedule(this::helloStaticPeers, d);
    }

    /** Sends a hello to every configured address that has no link yet. */
    private void helloStaticPeers() {
        if (udp == null) return;
        for (InetSocketAddress a : cfg.staticPeers) {
            InetSocketAddress r = a.isUnresolved() ? new InetSocketAddress(a.getHostString(), a.getPort()) : a;
            if (r.isUnresolved()) continue; // DNS failed; next time
            boolean linked = false;
            for (UdpTransport.UdpLink l : udp.links()) {
                if (l.addr.equals(r)) linked = true;
            }
            if (!linked) udp.hello(r, Link.Kind.STATIC);
        }
    }

    private final UdpTransport.Callback udpCallback = new UdpTransport.Callback() {
        @Override
        public void onLinkUp(UdpTransport.UdpLink link, boolean isNew) {
            post(() -> {
                log("link up: " + Bytes.hex(link.node, 0, 4) + " " + link.describe() + " their="
                        + Bytes.hex(link.theirEph, 0, 3));
                // Introduce ourselves and pass on what we know, so the new neighbour can reach the
                // rest of the mesh through us.
                Frame a = Announce.build(id, cfg.mesh, cfg.name, tags(), cfg.relay ? Announce.FLAG_RELAY : 0,
                        System.currentTimeMillis());
                markSeen(a.packetId);
                link.send(a.encode());
                if (cfg.relay) {
                    // Everyone we know of, so the new neighbour's view of the mesh fills in at once.
                    long cutoff = System.currentTimeMillis() - PEER_FORGET;
                    List<byte[]> known = new ArrayList<>();
                    synchronized (peers) {
                        for (Peer p : peers.values()) {
                            if (p.announceFrame != null && p.announced > cutoff && !Arrays.equals(p.nodeId, link.node)) {
                                known.add(p.announceFrame);
                            }
                        }
                    }
                    for (byte[] k : known) {
                        try {
                            Frame f = Frame.decode(k);
                            if (f.hops + 1 > Frame.MAX_HOPS) continue;
                            f.hops++;
                            link.send(f.encode());
                        } catch (MeshException ignored) {
                        }
                    }
                }
                refreshVia();
                stateChanged();
            });
        }

        @Override
        public void onLinkDown(UdpTransport.UdpLink link) {
            post(() -> {
                log("link down: " + Bytes.hex(link.node, 0, 4));
                refreshVia();
                stateChanged();
            });
        }

        @Override
        public void onUdpFrame(UdpTransport.UdpLink link, byte[] frame) {
            post(() -> onFrame(frame, link));
        }

        @Override
        public void onStunReply(byte[] nonce, InetSocketAddress mapped) {
            post(() -> {
                reflexive = mapped;
                reflexiveAt = System.currentTimeMillis();
                byte[] pending = stunWaiting.remove(Bytes.hex(nonce));
                if (pending != null) sendPunchNow(pending, false);
            });
        }

        @Override
        public void onBeacon(byte[] node, InetSocketAddress from) {
        }
    };

    // ------------------------------------------------------------------ routing

    private boolean markSeen(byte[] pid) {
        String k = Bytes.hex(pid);
        if (seen.containsKey(k)) return false;
        seen.put(k, System.currentTimeMillis());
        return true;
    }

    private boolean onServer(byte[] node) {
        synchronized (serverPresent) {
            return serverPresent.contains(Bytes.hex(node));
        }
    }

    private boolean serverUp() {
        return server != null && server.isUp();
    }

    /** Sends a frame we originated. */
    private void emit(Frame f) {
        markSeen(f.packetId);
        byte[] b = f.encode();
        if (f.isUnicast()) {
            UdpTransport.UdpLink direct = udp == null ? null : udp.link(f.dst);
            // Rely on the direct path alone only once data has actually come back over it.
            boolean directFresh = direct != null && System.currentTimeMillis() - direct.lastDataRx < 20000;
            if (direct != null) direct.send(b);
            if (directFresh) return;
            boolean viaServer = serverUp() && (onServer(f.dst) || (f.flags & Frame.FLAG_STORE) != 0);
            if (serverUp()) server.send(b);
            Peer p;
            synchronized (peers) {
                p = peers.get(Bytes.hex(f.dst));
            }
            if (p != null && p.path != null && p.path.isUp() && p.path.kind() != Link.Kind.SERVER) {
                p.path.send(b);
            } else if (!viaServer && direct == null && udp != null) {
                for (UdpTransport.UdpLink l : udp.links()) l.send(b); // flood; relays find the way
            }
            return;
        }
        if (serverUp()) server.send(b);
        if (udp != null) for (UdpTransport.UdpLink l : udp.links()) l.send(b);
    }

    private void onFrame(byte[] data, Link from) {
        Frame f;
        try {
            f = Frame.decode(data);
        } catch (MeshException e) {
            return;
        }
        if (f.hops > Frame.MAX_HOPS || Arrays.equals(f.src, id.nodeId)) return;
        if (!markSeen(f.packetId)) return;
        heard(f.src, from, f.hops);
        try {
            switch (f.type) {
                case Frame.ANNOUNCE:
                    onAnnounce(f, from);
                    break;
                case Frame.VOICE_KEY:
                    onVoiceKey(f);
                    break;
                case Frame.VOICE:
                    onVoice(f);
                    break;
                case Frame.MESSAGE:
                    onMessageFrame(f);
                    break;
                case Frame.PUNCH:
                    if (Arrays.equals(f.dst, id.nodeId)) onPunch(f);
                    break;
                default:
                    break;
            }
        } catch (MeshException e) {
            log("dropped " + f.type + " from " + Bytes.hex(f.src, 0, 4) + ": " + e.getMessage());
        }
        if (cfg.relay) relay(f, from);
    }

    /**
     * Passes a frame on (Reticulum-style transport): between the server and LAN phones that
     * aren't on a server, and between LAN segments. Duplicate suppression by packet id plus the
     * hop limit keep floods finite; paths heal as announces keep flowing.
     */
    private void relay(Frame f, Link from) {
        if (f.isUnicast() && Arrays.equals(f.dst, id.nodeId)) return;
        if (f.hops + 1 > Frame.MAX_HOPS) return;
        f.hops++;
        byte[] b = f.encode();
        boolean fromServer = from.kind() == Link.Kind.SERVER;
        boolean srcOnServer = serverUp() && onServer(f.src);
        if (!fromServer && serverUp() && !srcOnServer) {
            if (!f.isUnicast() || onServer(f.dst) || (f.flags & Frame.FLAG_STORE) != 0) server.send(b);
        }
        if (udp == null) return;
        UdpTransport.UdpLink toDst = f.isUnicast() ? udp.link(f.dst) : null;
        for (UdpTransport.UdpLink l : udp.links()) {
            if (l == from || Arrays.equals(l.node, f.src)) continue;
            boolean peerOnServer = serverUp() && onServer(l.node);
            if (peerOnServer && (fromServer || srcOnServer)) continue; // it has the server path
            if (f.isUnicast()) {
                if (toDst != null && l != toDst) continue;
                if (toDst == null && serverUp() && onServer(f.dst)) continue;
            }
            l.send(b);
        }
    }

    private void heard(byte[] node, Link from, int hops) {
        Peer p;
        synchronized (peers) {
            p = peers.get(Bytes.hex(node));
        }
        if (p == null) return;
        p.lastHeard = System.currentTimeMillis();
        if (from.kind() == Link.Kind.SERVER && hops > 0) p.relayedViaServer = p.lastHeard;
        if (from.kind() != Link.Kind.SERVER && (p.path == null || !p.path.isUp() || hops <= p.hops)) {
            p.path = from;
            p.hops = hops;
        }
    }

    /** Recomputes how each peer is reachable; notifies if anything changed. */
    private void refreshVia() {
        boolean changed = false;
        long now = System.currentTimeMillis();
        ServerLink srv = server;
        String myServer = srv != null && serverUp() ? srv.config.name : null;
        String myServerId = srv != null ? srv.serverId : null;
        synchronized (peers) {
            for (Peer p : peers.values()) {
                Peer.Via v = Peer.Via.OFFLINE;
                String viaServer = null, peerServer = null, relay = null;
                UdpTransport.UdpLink l = udp == null ? null : udp.link(p.nodeId);
                if (l != null) {
                    v = l.kind == Link.Kind.LAN ? Peer.Via.LAN : l.kind == Link.Kind.STATIC ? Peer.Via.STATIC : Peer.Via.DIRECT;
                } else if (serverUp() && onServer(p.nodeId)) {
                    v = Peer.Via.SERVER;
                    viaServer = myServer;
                    synchronized (serverPresent) {
                        peerServer = serverWhere.get(p.idHex());
                    }
                } else if (p.path != null && p.path.isUp() && p.path.kind() != Link.Kind.SERVER
                        && now - p.lastHeard < RELAY_HEARD_TTL) {
                    v = Peer.Via.RELAY;
                    if (p.path instanceof UdpTransport.UdpLink) {
                        Peer r = peers.get(Bytes.hex(((UdpTransport.UdpLink) p.path).node));
                        if (r != null) relay = r.displayName();
                    }
                } else if (serverUp() && now - p.relayedViaServer < RELAY_HEARD_TTL) {
                    v = Peer.Via.RELAY; // a LAN phone bridged onto the server by another phone
                    viaServer = myServer;
                }
                boolean same = peerServer != null && peerServer.equals(myServerId);
                if (v != p.via || !java.util.Objects.equals(viaServer, p.viaServer)
                        || !java.util.Objects.equals(peerServer, p.peerServer) || same != p.sameServer
                        || !java.util.Objects.equals(relay, p.relayName)) {
                    p.via = v;
                    p.viaServer = viaServer;
                    p.peerServer = peerServer;
                    p.sameServer = same;
                    p.relayName = relay;
                    changed = true;
                }
            }
        }
        if (changed) peersChanged();
    }

    // ------------------------------------------------------------------ announces

    private void announce() {
        id.rotateIfNeeded(System.currentTimeMillis());
        lastAnnounce = System.currentTimeMillis();
        emit(Announce.build(id, cfg.mesh, cfg.name, tags(), cfg.relay ? Announce.FLAG_RELAY : 0, lastAnnounce));
    }

    /** Someone sent us something we couldn't open (no wrap for us): they need our prekey. */
    private void reannounceSoon() {
        long now = System.currentTimeMillis();
        if (now - lastReannounceRequest < 60000) return;
        lastReannounceRequest = now;
        announce();
    }

    private void onAnnounce(Frame f, Link from) throws MeshException {
        Announce a = Announce.parse(f, cfg.mesh, curve);
        String k = Bytes.hex(a.nodeId);
        boolean changed;
        synchronized (peers) {
            Peer p = peers.get(k);
            if (p == null) {
                p = new Peer(a.nodeId);
                peers.put(k, p);
                changed = true;
            } else {
                if (a.timestamp < p.announced) return; // older than what we have
                changed = !a.name.equals(p.name) || !sameTags(a.tags, p.tags) || a.prekeyId != p.prekeyId;
            }
            p.name = a.name;
            p.edPublic = a.edPublic;
            p.prekeyId = a.prekeyId;
            p.prekeyPublic = a.prekeyPublic;
            p.announced = a.timestamp;
            p.tags = a.tags;
            p.lastHeard = System.currentTimeMillis();
            p.announceFrame = f.encode();
            if (from.kind() != Link.Kind.SERVER) {
                p.path = from;
                p.hops = f.hops;
            } else if (f.hops > 0) {
                p.relayedViaServer = p.lastHeard;
            }
        }
        refreshVia();
        if (changed) peersChanged();
    }

    private static boolean sameTags(List<byte[]> a, List<byte[]> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!Arrays.equals(a.get(i), b.get(i))) return false;
        return true;
    }

    // ------------------------------------------------------------------ recipients

    private List<Seal.Recipient> recipients(Target t) {
        List<Seal.Recipient> out = new ArrayList<>();
        long cutoff = System.currentTimeMillis() - PEER_FORGET;
        synchronized (peers) {
            if (t.isPrivate()) {
                Peer p = peers.get(Bytes.hex(t.node));
                if (p != null && p.prekeyPublic != null) out.add(new Seal.Recipient(p.nodeId, p.prekeyId, p.prekeyPublic));
                return out;
            }
            for (Peer p : peers.values()) {
                if (p.prekeyPublic == null || p.announced < cutoff || !p.inTalkgroup(t.talkgroup.tag)) continue;
                out.add(new Seal.Recipient(p.nodeId, p.prekeyId, p.prekeyPublic));
            }
        }
        // Online first, so the first chunk reaches the people listening now.
        out.sort((a, b) -> Boolean.compare(!isOnline(a.nodeId), !isOnline(b.nodeId)));
        return out;
    }

    private boolean isOnline(byte[] node) {
        synchronized (peers) {
            Peer p = peers.get(Bytes.hex(node));
            return p != null && p.via != Peer.Via.OFFLINE;
        }
    }

    private byte[] salt(Target t) {
        return t.isPrivate() ? cfg.mesh.key : t.talkgroup.key;
    }

    // ------------------------------------------------------------------ voice: send

    /**
     * Starts a transmission. Encrypted audio packets then go out with {@link TxStream#send}.
     *
     * @return the stream; {@link TxStream#recipients} tells how many phones can decrypt it
     */
    public TxStream startTalk(Target t, int codec, int sampleRate, int frameMs) {
        TxStream s = new TxStream(t);
        post(() -> {
            if (mTx != null && !mTx.ended) {
                sendVoice(mTx, new byte[0], true);
                mTx.ended = true;
            }
            mTx = s;
            List<Seal.Recipient> rcpt = recipients(t);
            s.recipients = rcpt.size();
            byte[] meta = new Bytes.Writer().str8(cfg.name).u8(codec).u16(sampleRate).u8(frameMs).bytes();
            int flags = t.isPrivate() ? Frame.FLAG_PRIVATE : Frame.FLAG_GROUP;
            try {
                s.keyFrames = Seal.build(curve, id, Frame.VOICE_KEY, flags, t.dst(), salt(t), s.streamId, s.key, meta, rcpt);
            } catch (MeshException e) {
                log("tx setup failed: " + e.getMessage());
                return;
            }
            if (rcpt.isEmpty()) log("transmitting, but nobody in " + (t.isPrivate() ? "the call" : t.talkgroup.name) + " can hear it yet");
            for (Frame f : s.keyFrames) emit(f);
            // Resend the key twice: UDP may drop it, and phones can tune in a moment late.
            for (long d : new long[]{400, 1500}) {
                schedule(() -> {
                    if (s.ended) return;
                    for (Frame f : s.keyFrames) emit(new Frame(f.type, 0, f.flags, Crypto.random(8), f.src, f.dst, f.body));
                }, d);
            }
            if (t.isPrivate()) privateActivity(t.node);
        });
        return s;
    }

    private void sendVoice(TxStream s, byte[] payload, boolean end) {
        if (s.ended || s.seq >= 0xFFFF) return;
        int seq = s.seq++;
        int flags = end ? 1 : 0;
        byte[] aad = new Bytes.Writer().raw(s.streamId).u16(seq).u8(flags).bytes();
        byte[] ct = Crypto.seal(s.key, Seal.voiceNonce(s.streamId, seq), aad, payload);
        int fflags = s.target.isPrivate() ? Frame.FLAG_PRIVATE : Frame.FLAG_GROUP;
        emit(new Frame(Frame.VOICE, fflags, id.nodeId, s.target.dst(), Bytes.concat(aad, ct)));
        if (s.target.isPrivate() && seq % 50 == 0) privateActivity(s.target.node);
    }

    // ------------------------------------------------------------------ voice: receive

    private Keys.Talkgroup groupFor(Frame f) {
        return f.isGroup() ? cfg.talkgroupByTag(f.dst) : null;
    }

    private boolean addressedToUs(Frame f) {
        if (f.isGroup()) return groupFor(f) != null;
        return Arrays.equals(f.dst, id.nodeId);
    }

    private void onVoiceKey(Frame f) throws MeshException {
        if (!addressedToUs(f)) return;
        byte[] sid = Seal.streamIdOf(f);
        if (sid == null || rx.containsKey(Bytes.hex(sid))) return;
        Keys.Talkgroup tg = groupFor(f);
        Seal.Opened o = Seal.open(curve, id, f, tg != null ? tg.key : cfg.mesh.key);
        if (o == null) {
            reannounceSoon(); // a chunk for others; if none has us, the sender lacks our prekey
            return;
        }
        Bytes.Reader r = new Bytes.Reader(o.payload);
        String name = r.str8();
        int codec = r.u8(), rate = r.u16(), ms = r.u8();
        RxStream s = new RxStream(o.streamId, f.src, name, tg, o.contentKey, codec, rate, ms);
        rx.put(s.id, s);
        log("rx start " + name + (tg != null ? " on " + tg.name : " (private)"));
        for (Listener l : listeners) l.onRxStart(s);
        if (tg == null) privateActivity(f.src);
        List<Frame> early = earlyVoice.remove(s.id);
        earlyAt.remove(s.id);
        if (early != null) for (Frame e : early) deliverVoice(s, e);
        armRxTimer();
    }

    private void onVoice(Frame f) throws MeshException {
        if (!addressedToUs(f) || f.body.length < 11) return;
        String sid = Bytes.hex(f.body, 0, 8);
        RxStream s = rx.get(sid);
        if (s == null) {
            // The key frame may still be on its way (another path): hold a few seconds of audio.
            List<Frame> l = earlyVoice.computeIfAbsent(sid, k -> new ArrayList<>());
            if (l.size() < 100) l.add(f);
            earlyAt.putIfAbsent(sid, System.currentTimeMillis());
            armRxTimer();
            return;
        }
        deliverVoice(s, f);
    }

    private void deliverVoice(RxStream s, Frame f) {
        if (s.ended) return;
        try {
            Bytes.Reader r = new Bytes.Reader(f.body);
            r.raw(8);
            int seq = r.u16();
            int flags = r.u8();
            byte[] aad = Arrays.copyOf(f.body, 11);
            byte[] payload = Crypto.open(s.key, Seal.voiceNonce(s.streamId, seq), aad, r.rest());
            if (!s.seen.add(seq)) return;
            s.lastRx = System.currentTimeMillis();
            s.lastSeq = Math.max(s.lastSeq, seq);
            if (payload.length > 0) for (Listener l : listeners) l.onRxAudio(s, seq, payload);
            if ((flags & 1) != 0) endRx(s);
        } catch (MeshException e) {
            // corrupt or forged packet: ignore
        }
    }

    private void endRx(RxStream s) {
        if (s.ended) return;
        s.ended = true;
        Crypto.wipe(s.key);
        log("rx end " + s.fromName);
        for (Listener l : listeners) l.onRxEnd(s);
        // keep the id for a while so late duplicates don't restart it
        schedule(() -> rx.remove(s.id), 30000);
    }

    private void armRxTimer() {
        if (rxTimer != null && !rxTimer.isDone()) return;
        rxTimer = exec.scheduleWithFixedDelay(() -> post(this::checkRx), 250, 250, TimeUnit.MILLISECONDS);
    }

    private void checkRx() {
        long now = System.currentTimeMillis();
        boolean active = false;
        for (RxStream s : new ArrayList<>(rx.values())) {
            if (s.ended) continue;
            if (now - s.lastRx > RX_TIMEOUT) endRx(s);
            else active = true;
        }
        for (Iterator<Map.Entry<String, Long>> it = earlyAt.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (now - e.getValue() > 3000) {
                earlyVoice.remove(e.getKey());
                it.remove();
            } else {
                active = true;
            }
        }
        if (!active && rxTimer != null) {
            rxTimer.cancel(false); // nothing playing: no more ticking
            rxTimer = null;
        }
    }

    // ------------------------------------------------------------------ messages

    /**
     * Sends a message (any thread). Private messages to phones that are offline are kept by the
     * server and delivered when they reconnect.
     *
     * @return number of phones it was encrypted for (0 = nobody can read it yet)
     */
    public int sendMessage(Target t, byte[] payload) {
        List<Seal.Recipient> rcpt = recipients(t);
        if (rcpt.isEmpty()) {
            post(this::reannounceSoon);
            return 0;
        }
        int flags = t.isPrivate() ? (Frame.FLAG_PRIVATE | Frame.FLAG_STORE) : Frame.FLAG_GROUP;
        byte[] key = Crypto.random(32);
        try {
            List<Frame> frames = Seal.build(curve, id, Frame.MESSAGE, flags, t.dst(), salt(t), Crypto.random(8),
                    key, payload, rcpt);
            post(() -> {
                for (Frame f : frames) emit(f);
            });
        } catch (MeshException e) {
            return 0;
        } finally {
            Crypto.wipe(key);
        }
        return rcpt.size();
    }

    private void onMessageFrame(Frame f) throws MeshException {
        if (!addressedToUs(f)) return;
        byte[] sid = Seal.streamIdOf(f);
        if (sid == null || openedMessages.containsKey(Bytes.hex(sid))) return;
        Keys.Talkgroup tg = groupFor(f);
        Seal.Opened o = Seal.open(curve, id, f, tg != null ? tg.key : cfg.mesh.key);
        if (o == null) return;
        openedMessages.put(Bytes.hex(sid), System.currentTimeMillis());
        Peer p = peer(f.src);
        String name = p != null ? p.displayName() : Bytes.hex(f.src, 0, 4);
        Message m = new Message(f.src, name, tg, o.payload, o.timestamp);
        for (Listener l : listeners) l.onMessage(m);
    }

    // ------------------------------------------------------------------ hole punching

    private void privateActivity(byte[] node) {
        String k = Bytes.hex(node);
        Long prev = privateActive.put(k, System.currentTimeMillis());
        if (prev == null || System.currentTimeMillis() - prev > 30000) ensureDirect(node);
    }

    /** Tries to set up a direct path to a phone for a private call (via the server's help). */
    private void ensureDirect(byte[] node) {
        if (!cfg.directPrivateCalls || udp == null || !serverUp() || server.udpPort <= 0) return;
        if (udp.link(node) != null || !onServer(node)) return;
        startPunch(node, false);
    }

    private void startPunch(byte[] node, boolean reply) {
        if (reflexive != null && System.currentTimeMillis() - reflexiveAt < 60000) {
            sendPunchNow(node, reply);
            return;
        }
        ServerLink s = server;
        if (s == null) return;
        byte[] nonce = Crypto.random(8);
        stunWaiting.put(Bytes.hex(nonce), node);
        String host = URI.create(s.config.url).getHost();
        int port = s.udpPort;
        Thread t = new Thread(() -> {
            try {
                InetSocketAddress srv = new InetSocketAddress(InetAddress.getByName(host), port);
                for (int i = 0; i < 3 && running; i++) {
                    udp.stun(srv, nonce);
                    Thread.sleep(300);
                }
            } catch (IOException | InterruptedException ignored) {
            }
        }, "mesh-stun");
        t.setDaemon(true);
        t.start();
        // No STUN answer (UDP blocked)? Send local candidates anyway.
        schedule(() -> {
            byte[] n = stunWaiting.remove(Bytes.hex(nonce));
            if (n != null) sendPunchNow(n, reply);
        }, 1500);
    }

    private void sendPunchNow(byte[] node, boolean reply) {
        List<InetSocketAddress> cands = new ArrayList<>();
        if (reflexive != null) cands.add(reflexive);
        for (InetAddress a : UdpTransport.localAddresses()) cands.add(new InetSocketAddress(a, udp.port()));
        Bytes.Writer w = new Bytes.Writer().u8(reply ? 1 : 0).u8(Math.min(8, cands.size()));
        for (int i = 0; i < Math.min(8, cands.size()); i++) {
            byte[] ip = cands.get(i).getAddress().getAddress();
            w.u8(ip.length == 4 ? 4 : 6).raw(ip).u16(cands.get(i).getPort());
        }
        byte[] nonce = Crypto.random(12);
        byte[] aad = Bytes.concat(id.nodeId, node);
        Frame f = new Frame(Frame.PUNCH, 0, id.nodeId, node,
                Bytes.concat(nonce, Crypto.seal(cfg.mesh.controlKey, nonce, aad, w.bytes())));
        emit(f);
    }

    private void onPunch(Frame f) throws MeshException {
        byte[] nonce = Arrays.copyOf(f.body, 12);
        byte[] plain = Crypto.open(cfg.mesh.controlKey, nonce, Bytes.concat(f.src, f.dst),
                Arrays.copyOfRange(f.body, 12, f.body.length));
        Bytes.Reader r = new Bytes.Reader(plain);
        boolean isReply = r.u8() == 1;
        int n = r.u8();
        List<InetSocketAddress> cands = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int fam = r.u8();
            byte[] ip = r.raw(fam == 6 ? 16 : 4);
            int port = r.u16();
            try {
                cands.add(new InetSocketAddress(InetAddress.getByAddress(ip), port));
            } catch (IOException ignored) {
            }
        }
        if (udp == null || !cfg.directPrivateCalls) return;
        if (!isReply) startPunch(f.src, true);
        byte[] node = f.src;
        // Both sides fire hellos at each other's candidates; whichever pair of NAT mappings
        // opens first wins.
        for (int i = 0; i < 15; i++) {
            schedule(() -> {
                if (udp == null || udp.link(node) != null) return;
                for (InetSocketAddress c : cands) udp.hello(c, node, Link.Kind.DIRECT);
            }, i * 300L);
        }
    }

    // ------------------------------------------------------------------ housekeeping

    private void housekeeping() {
        long now = System.currentTimeMillis();
        if (id.rotateIfNeeded(now)) {
            for (Listener l : listeners) l.onIdentityChanged();
            if (isConnected()) announce();
        } else if (isConnected() && now - lastAnnounce > REANNOUNCE_INTERVAL) {
            announce();
        }
        if (udp != null) {
            udp.expire(now, LAN_LINK_TTL, DIRECT_LINK_TTL);
            // Keep direct (NAT) links open only while a private call is going on.
            for (UdpTransport.UdpLink l : udp.links()) {
                Long act = privateActive.get(Bytes.hex(l.node));
                if (l.kind == Link.Kind.DIRECT && act != null && now - act < PRIVATE_ACTIVE_MS) l.keepalive();
            }
            if (now - lastBeacon >= BEACON_INTERVAL) discover();
            else helloStaticPeers();
        }
        privateActive.values().removeIf(t -> now - t > PRIVATE_ACTIVE_MS);
        openedMessages.values().removeIf(t -> now - t > 48 * 3600 * 1000L);
        boolean removed;
        synchronized (peers) {
            removed = peers.values().removeIf(p -> now - Math.max(p.announced, p.lastHeard) > PEER_FORGET);
        }
        refreshVia();
        if (removed) peersChanged();
        stateChanged();
    }

    /** For keepalives of direct links while a private call is on (called by the app's timer). */
    public void privateCallTick() {
        post(() -> {
            if (udp == null) return;
            long now = System.currentTimeMillis();
            for (UdpTransport.UdpLink l : udp.links()) {
                Long act = privateActive.get(Bytes.hex(l.node));
                if (l.kind == Link.Kind.DIRECT && act != null && now - act < PRIVATE_ACTIVE_MS
                        && now - l.lastTx > 12000) {
                    l.keepalive();
                }
            }
        });
    }

    /** Diagnostics for the settings screen. */
    public String describeLinks() {
        StringBuilder sb = new StringBuilder();
        ServerLink s = server;
        sb.append("Server: ").append(s != null && s.isUp() ? s.config.name + " (" + s.serverId + ")" : serverState);
        UdpTransport u = udp;
        if (u != null) {
            sb.append("\nUDP port ").append(u.port());
            for (UdpTransport.UdpLink l : u.links()) {
                Peer p = peer(l.node);
                sb.append("\n").append(p != null ? p.displayName() : Bytes.hex(l.node, 0, 4)).append(": ").append(l.describe());
            }
        }
        return sb.toString();
    }
}
