package me.radiomesh.mesh;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Direct phone-to-phone links over UDP (LAN, hole-punched, or configured addresses).
 *
 * <pre>
 * BEACON  A0 nonce(12) AESGCM(linkKey,   nodeId(16) ts(8) port(2))            LAN discovery (broadcast)
 * HELLO   A1 nonce(12) AESGCM(linkKey,   nodeId(16) edPub(32) eph(32) ts(8) flags(1) sig(64))
 * DATA    A2 sender(8) counter(8) AESGCM(sessionKey, frame)                  frame = mesh frame or empty (keepalive)
 * STUN    B0 nonce(8)  ->  B1 nonce(8) family(1) ip(4|16) port(2)            "what's my public address" (server)
 * </pre>
 * Only phones holding the mesh key can produce or read beacons and hellos. Session keys come from
 * ECDH of fresh ephemeral keys (forward secret), bound to both identities by the signatures.
 */
final class UdpTransport {
    static final int BEACON = 0xA0, HELLO = 0xA1, DATA = 0xA2, STUN_REQ = 0xB0, STUN_RESP = 0xB1;
    private static final byte[] SIG_LABEL = Bytes.utf8("PTTLNK1");
    private static final long HELLO_MAX_SKEW_MS = 10 * 60 * 1000L;

    interface Callback {
        void onLinkUp(UdpLink link, boolean isNew);

        void onLinkDown(UdpLink link);

        void onUdpFrame(UdpLink link, byte[] frame);

        void onStunReply(byte[] nonce, InetSocketAddress mapped);

        /** A beacon from a phone with the same mesh key (already handled; for logging/UI). */
        void onBeacon(byte[] node, InetSocketAddress from);
    }

    private final Curve curve;
    private final Identity id;
    private final Keys.Mesh mesh;
    private final Callback cb;
    private DatagramSocket socket;
    private Thread reader;
    private volatile boolean running;
    private final Map<String, UdpLink> links = new ConcurrentHashMap<>();
    private final Map<String, UdpLink> byPrefix = new ConcurrentHashMap<>();
    /** Our ephemeral key per peer while a handshake is in flight (hex node -> priv, created). */
    private final Map<String, long[]> pendingAt = new HashMap<>();
    private final Map<String, byte[]> pendingEph = new HashMap<>();
    /** How we got to an address, so the link gets the right kind. */
    private final Map<String, Link.Kind> addrKind = new ConcurrentHashMap<>();

    UdpTransport(Curve curve, Identity id, Keys.Mesh mesh, Callback cb) {
        this.curve = curve;
        this.id = id;
        this.mesh = mesh;
        this.cb = cb;
    }

    /** Binds the port (or any free port if taken). */
    void start(int port) throws SocketException {
        DatagramSocket s;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(port));
        } catch (SocketException e) {
            s = new DatagramSocket(0);
        }
        s.setBroadcast(true);
        socket = s;
        running = true;
        reader = new Thread(this::readLoop, "mesh-udp");
        reader.setDaemon(true);
        reader.start();
    }

    int port() {
        return socket == null ? 0 : socket.getLocalPort();
    }

    void stop() {
        running = false;
        if (socket != null) socket.close();
        for (UdpLink l : links.values()) l.up = false;
        links.clear();
        byPrefix.clear();
    }

    private void readLoop() {
        byte[] buf = new byte[65536];
        while (running) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(p);
            } catch (IOException e) {
                if (!running) return;
                continue;
            }
            if (p.getLength() < 1) continue;
            InetSocketAddress from = (InetSocketAddress) p.getSocketAddress();
            byte[] data = Arrays.copyOfRange(p.getData(), p.getOffset(), p.getOffset() + p.getLength());
            try {
                switch (data[0] & 0xFF) {
                    case BEACON:
                        onBeacon(data, from);
                        break;
                    case HELLO:
                        onHello(data, from);
                        break;
                    case DATA:
                        onData(data, from);
                        break;
                    case STUN_RESP:
                        onStun(data);
                        break;
                    default:
                        break;
                }
            } catch (MeshException | RuntimeException e) {
                // not for us / corrupt / wrong mesh key: ignore silently
            }
        }
    }

    private boolean sendTo(byte[] b, InetSocketAddress to) {
        DatagramSocket s = socket;
        if (s == null || to == null) return false;
        try {
            s.send(new DatagramPacket(b, b.length, to));
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ beacons

    void beacon() {
        byte[] plain = new Bytes.Writer().raw(id.nodeId).u64(System.currentTimeMillis()).u16(port()).bytes();
        byte[] nonce = Crypto.random(12);
        byte[] pkt = Bytes.concat(new byte[]{(byte) BEACON}, nonce, Crypto.seal(mesh.linkKey, nonce, new byte[]{(byte) BEACON}, plain));
        for (InetAddress b : broadcastAddresses()) {
            for (int port : new LinkedHashSet<>(Arrays.asList(port(), MeshNode.DEFAULT_UDP_PORT))) {
                sendTo(pkt, new InetSocketAddress(b, port));
            }
        }
    }

    static List<InetAddress> broadcastAddresses() {
        Set<InetAddress> out = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                } catch (SocketException e) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getBroadcast() != null) out.add(ia.getBroadcast());
                }
            }
        } catch (SocketException ignored) {
        }
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
        } catch (IOException ignored) {
        }
        return new ArrayList<>(out);
    }

    /** IPv4 addresses of this phone's non-loopback interfaces (hole punching candidates). */
    static List<InetAddress> localAddresses() {
        List<InetAddress> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                } catch (SocketException e) {
                    continue;
                }
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) out.add(a);
                }
            }
        } catch (SocketException ignored) {
        }
        return out;
    }

    private void onBeacon(byte[] d, InetSocketAddress from) throws MeshException {
        byte[] nonce = Arrays.copyOfRange(d, 1, 13);
        byte[] plain = Crypto.open(mesh.linkKey, nonce, new byte[]{(byte) BEACON}, Arrays.copyOfRange(d, 13, d.length));
        Bytes.Reader r = new Bytes.Reader(plain);
        byte[] node = r.raw(16);
        r.u64();
        int port = r.u16();
        if (Arrays.equals(node, id.nodeId)) return;
        InetSocketAddress addr = new InetSocketAddress(from.getAddress(), port);
        UdpLink l = links.get(Bytes.hex(node));
        cb.onBeacon(node, addr);
        if (l != null && l.up) {
            l.lastRx = System.currentTimeMillis();
            return;
        }
        addrKind.put(key(addr), Link.Kind.LAN);
        hello(addr, node, false);
    }

    // ------------------------------------------------------------------ handshake

    private static String key(InetSocketAddress a) {
        return a.getAddress().getHostAddress() + ":" + a.getPort();
    }

    /** Starts (or answers) a handshake with whoever is at {@code to}. */
    void hello(InetSocketAddress to, byte[] expectNode, boolean reply) {
        byte[] eph;
        if (expectNode != null) {
            // Already linked (e.g. the link came up while hellos to other candidate addresses
            // were still going out): keep its key, or the other side would rekey and flap.
            UdpLink l = links.get(Bytes.hex(expectNode));
            if (l != null && l.up) {
                sendHello(to, l.myEph, reply);
                return;
            }
        }
        String peerKey = expectNode != null ? Bytes.hex(expectNode) : "addr:" + key(to);
        synchronized (pendingEph) {
            eph = pendingEph.get(peerKey);
            if (eph == null) {
                eph = curve.x25519Private();
                pendingEph.put(peerKey, eph);
                pendingAt.put(peerKey, new long[]{System.currentTimeMillis()});
            }
        }
        sendHello(to, eph, reply);
    }

    void hello(InetSocketAddress to, Link.Kind kind) {
        addrKind.put(key(to), kind);
        hello(to, null, false);
    }

    /** Hello to one of several candidate addresses of a known phone: same ephemeral key for all. */
    void hello(InetSocketAddress to, byte[] node, Link.Kind kind) {
        addrKind.put(key(to), kind);
        hello(to, node, false);
    }

    private void sendHello(InetSocketAddress to, byte[] ephPriv, boolean reply) {
        byte[] ephPub = curve.x25519Public(ephPriv);
        long ts = System.currentTimeMillis();
        byte[] sig = id.sign(Bytes.concat(SIG_LABEL, id.nodeId, ephPub, new Bytes.Writer().u64(ts).bytes()));
        byte[] plain = new Bytes.Writer().raw(id.nodeId).raw(id.edPublic).raw(ephPub).u64(ts)
                .u8(reply ? 1 : 0).raw(sig).bytes();
        byte[] nonce = Crypto.random(12);
        sendTo(Bytes.concat(new byte[]{(byte) HELLO}, nonce,
                Crypto.seal(mesh.linkKey, nonce, new byte[]{(byte) HELLO}, plain)), to);
    }

    private void onHello(byte[] d, InetSocketAddress from) throws MeshException {
        byte[] nonce = Arrays.copyOfRange(d, 1, 13);
        byte[] plain = Crypto.open(mesh.linkKey, nonce, new byte[]{(byte) HELLO}, Arrays.copyOfRange(d, 13, d.length));
        Bytes.Reader r = new Bytes.Reader(plain);
        byte[] node = r.raw(16);
        byte[] edPub = r.raw(32);
        byte[] theirEph = r.raw(32);
        long ts = r.u64();
        boolean isReply = r.u8() == 1;
        byte[] sig = r.raw(64);
        if (Arrays.equals(node, id.nodeId)) return;
        if (!Arrays.equals(Identity.nodeIdOf(edPub), node)) throw new MeshException("hello id mismatch");
        if (Math.abs(System.currentTimeMillis() - ts) > HELLO_MAX_SKEW_MS) throw new MeshException("stale hello");
        if (!curve.verify(edPub, Bytes.concat(SIG_LABEL, node, theirEph, new Bytes.Writer().u64(ts).bytes()), sig)) {
            throw new MeshException("bad hello signature");
        }
        String hex = Bytes.hex(node);
        UdpLink existing = links.get(hex);
        if (existing != null && existing.up && Arrays.equals(existing.theirEph, theirEph)) {
            existing.addr = from;
            existing.lastRx = System.currentTimeMillis();
            if (!isReply) sendHello(from, existing.myEph, true);
            return;
        }
        byte[] myEph;
        synchronized (pendingEph) {
            myEph = pendingEph.remove(hex);
            pendingAt.remove(hex);
            byte[] byAddr = pendingEph.remove("addr:" + key(from));
            pendingAt.remove("addr:" + key(from));
            if (myEph == null) myEph = byAddr;
            if (myEph == null) myEph = curve.x25519Private();
        }
        byte[] shared = curve.x25519(myEph, theirEph);
        boolean meLow = compare(id.nodeId, node) < 0;
        byte[] low = meLow ? id.nodeId : node, high = meLow ? node : id.nodeId;
        byte[] okm = Crypto.hkdf(mesh.linkKey, shared, Bytes.concat(Bytes.utf8("ptt link keys v1"), low, high), 64);
        Crypto.wipe(shared);
        Link.Kind kind = addrKind.get(key(from));
        if (kind == null) {
            InetAddress a = from.getAddress();
            kind = a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isLoopbackAddress()
                    ? Link.Kind.LAN : Link.Kind.DIRECT;
        }
        UdpLink l = new UdpLink(this, node, edPub, from, kind, myEph, theirEph,
                Arrays.copyOfRange(okm, meLow ? 0 : 32, meLow ? 32 : 64),
                Arrays.copyOfRange(okm, meLow ? 32 : 0, meLow ? 64 : 32));
        Crypto.wipe(okm);
        UdpLink old = links.put(hex, l);
        byPrefix.put(Bytes.hex(node, 0, 8), l);
        if (old != null) old.up = false;
        if (!isReply) sendHello(from, myEph, true);
        cb.onLinkUp(l, old == null || !old.up);
    }

    static int compare(byte[] a, byte[] b) {
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            int x = a[i] & 0xFF, y = b[i] & 0xFF;
            if (x != y) return x - y;
        }
        return a.length - b.length;
    }

    // ------------------------------------------------------------------ data

    boolean sendData(UdpLink l, byte[] frame) {
        long ctr;
        synchronized (l) {
            ctr = ++l.sendCounter;
        }
        byte[] hdr = new Bytes.Writer().u8(DATA).raw(id.nodeId, 0, 8).u64(ctr).bytes();
        byte[] nonce = new Bytes.Writer().u32(0).u64(ctr).bytes();
        return sendTo(Bytes.concat(hdr, Crypto.seal(l.sendKey, nonce, hdr, frame)), l.addr);
    }

    private void onData(byte[] d, InetSocketAddress from) throws MeshException {
        if (d.length < 17 + Crypto.GCM_TAG) return;
        UdpLink l = byPrefix.get(Bytes.hex(d, 1, 8));
        if (l == null || !l.up) return;
        byte[] hdr = Arrays.copyOf(d, 17);
        long ctr = new Bytes.Reader(d, 9, 8).u64();
        if (!l.acceptCounter(ctr)) return;
        byte[] nonce = new Bytes.Writer().u32(0).u64(ctr).bytes();
        byte[] frame = Crypto.open(l.recvKey, nonce, hdr, Arrays.copyOfRange(d, 17, d.length));
        l.commitCounter(ctr);
        l.lastRx = System.currentTimeMillis();
        l.lastDataRx = l.lastRx;
        if (!from.equals(l.addr)) l.addr = from; // peer roamed (NAT rebinding, new Wi-Fi address)
        if (frame.length > 0) cb.onUdpFrame(l, frame);
    }

    // ------------------------------------------------------------------ STUN

    void stun(InetSocketAddress server, byte[] nonce8) {
        sendTo(Bytes.concat(new byte[]{(byte) STUN_REQ}, nonce8), server);
    }

    private void onStun(byte[] d) throws MeshException {
        Bytes.Reader r = new Bytes.Reader(d, 1, d.length - 1);
        byte[] nonce = r.raw(8);
        int fam = r.u8();
        byte[] ip = r.raw(fam == 6 ? 16 : 4);
        int port = r.u16();
        try {
            cb.onStunReply(nonce, new InetSocketAddress(InetAddress.getByAddress(ip), port));
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ housekeeping

    UdpLink link(byte[] node) {
        UdpLink l = links.get(Bytes.hex(node));
        return l != null && l.up ? l : null;
    }

    List<UdpLink> links() {
        List<UdpLink> out = new ArrayList<>();
        for (UdpLink l : links.values()) if (l.up) out.add(l);
        return out;
    }

    /** Drops links that have gone quiet, and stale handshakes. */
    void expire(long now, long lanTtl, long directTtl) {
        for (UdpLink l : new ArrayList<>(links.values())) {
            long ttl = l.kind == Link.Kind.DIRECT ? directTtl : lanTtl;
            if (now - l.lastRx > ttl) {
                links.remove(Bytes.hex(l.node), l);
                byPrefix.remove(Bytes.hex(l.node, 0, 8), l);
                if (l.up) {
                    l.up = false;
                    cb.onLinkDown(l);
                }
            }
        }
        synchronized (pendingEph) {
            for (String k : new ArrayList<>(pendingAt.keySet())) {
                if (now - pendingAt.get(k)[0] > 30000) {
                    pendingAt.remove(k);
                    Crypto.wipe(pendingEph.remove(k));
                }
            }
        }
    }

    /** A UDP link to one phone. */
    static final class UdpLink implements Link {
        final UdpTransport t;
        final byte[] node;
        final byte[] edPublic;
        volatile InetSocketAddress addr;
        final Kind kind;
        final byte[] myEph, theirEph, sendKey, recvKey;
        long sendCounter;
        private long maxRecv;
        private final java.util.BitSet window = new java.util.BitSet(1024);
        volatile long lastRx = System.currentTimeMillis();
        /** Last authenticated data packet: proves both sides hold the same session keys. */
        volatile long lastDataRx;
        volatile long lastTx;
        volatile boolean up = true;
        final long created = System.currentTimeMillis();

        UdpLink(UdpTransport t, byte[] node, byte[] edPublic, InetSocketAddress addr, Kind kind, byte[] myEph,
                byte[] theirEph, byte[] sendKey, byte[] recvKey) {
            this.t = t;
            this.node = node;
            this.edPublic = edPublic;
            this.addr = addr;
            this.kind = kind;
            this.myEph = myEph;
            this.theirEph = theirEph;
            this.sendKey = sendKey;
            this.recvKey = recvKey;
        }

        synchronized boolean acceptCounter(long c) {
            if (c <= 0) return false;
            if (c > maxRecv) return true;
            long age = maxRecv - c;
            return age < 1024 && !window.get((int) (c % 1024));
        }

        synchronized void commitCounter(long c) {
            if (c > maxRecv) {
                for (long i = maxRecv + 1; i < c && i - maxRecv <= 1024; i++) window.clear((int) (i % 1024));
                maxRecv = c;
            }
            window.set((int) (c % 1024));
        }

        @Override
        public Kind kind() {
            return kind;
        }

        @Override
        public byte[] peer() {
            return node;
        }

        @Override
        public boolean send(byte[] frame) {
            if (!up) return false;
            lastTx = System.currentTimeMillis();
            return t.sendData(this, frame);
        }

        void keepalive() {
            send(new byte[0]);
        }

        @Override
        public boolean isUp() {
            return up;
        }

        @Override
        public String describe() {
            return kind + " " + addr.getAddress().getHostAddress() + ":" + addr.getPort();
        }
    }
}
