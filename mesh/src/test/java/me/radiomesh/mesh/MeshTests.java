package me.radiomesh.mesh;

import java.io.File;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Tests for the mesh core. Plain main() runner (no test framework needed):
 * {@code ./gradlew :mesh:meshTest}. Integration tests start the Go coordination server when
 * PTT_COORD_SERVER points at its binary, and are skipped otherwise.
 */
public final class MeshTests {
    static final Curve CURVE = new JdkCurve();
    static int failures;

    public static void main(String[] args) throws Exception {
        List<String> only = Arrays.asList(args);
        for (Method m : MeshTests.class.getDeclaredMethods()) {
            if (!m.getName().startsWith("test")) continue;
            if (!only.isEmpty() && !only.contains(m.getName())) continue;
            long t0 = System.currentTimeMillis();
            try {
                m.invoke(null);
                System.out.printf("PASS %s (%d ms)%n", m.getName(), System.currentTimeMillis() - t0);
            } catch (java.lang.reflect.InvocationTargetException e) {
                if (e.getCause() instanceof Skip) {
                    System.out.println("SKIP " + m.getName() + ": " + e.getCause().getMessage());
                    continue;
                }
                failures++;
                System.out.println("FAIL " + m.getName());
                e.getCause().printStackTrace(System.out);
            }
        }
        for (Process p : SERVERS) p.destroy();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static final class Skip extends RuntimeException {
        Skip(String m) {
            super(m);
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void eq(Object a, Object b, String what) {
        if (a == null ? b != null : !a.equals(b)) throw new AssertionError(what + ": expected " + b + " got " + a);
    }

    // ------------------------------------------------------------------ crypto

    static void testCurveVectors() throws Exception {
        // RFC 7748 6.1
        byte[] alice = Bytes.unhex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        byte[] bob = Bytes.unhex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb");
        eq(Bytes.hex(CURVE.x25519Public(alice)), "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", "alice pub");
        eq(Bytes.hex(CURVE.x25519(alice, CURVE.x25519Public(bob))),
                "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742", "shared");
        // RFC 8032 7.1 test 1
        byte[] sk = Bytes.unhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
        byte[] pk = CURVE.ed25519Public(sk);
        eq(Bytes.hex(pk), "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "ed pub");
        byte[] sig = CURVE.sign(sk, new byte[0]);
        eq(Bytes.hex(sig), "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b", "ed sig");
        check(CURVE.verify(pk, new byte[0], sig), "verify");
        check(!CURVE.verify(pk, new byte[]{1}, sig), "verify wrong msg");
    }

    static void testServerUrlDefaultPort() {
        eq(ServerConfig.normalize("ptt1.example.com"), "https://ptt1.example.com:8443", "bare host");
        eq(ServerConfig.normalize("https://ptt1.example.com/"), "https://ptt1.example.com:8443", "https no port");
        eq(ServerConfig.normalize("https://ptt1.example.com:443"), "https://ptt1.example.com:443", "explicit 443");
        eq(ServerConfig.normalize("100.64.0.5:9000"), "https://100.64.0.5:9000", "explicit port");
        eq(ServerConfig.normalize("http://127.0.0.1:8080"), "http://127.0.0.1:8080", "plain http");
        eq(ServerConfig.normalize("https://[fd00::1]"), "https://[fd00::1]:8443", "ipv6");
        eq(new ServerConfig("ptt1.example.com").wsUri().toString(), "wss://ptt1.example.com:8443/v1/ws", "ws uri");
    }

    static void testFederationLine() {
        check(MeshNode.federationLine("{\"server\":\"a\"}").contains("off"), "off");
        check(MeshNode.federationLine("{\"federated\":2,\"federation_known\":2}").contains("linked with 2 other servers"), "all");
        check(MeshNode.federationLine("{\"federated\":0,\"federation_known\":1}").startsWith("✗"), "none");
        check(MeshNode.federationLine("{\"federated\":0,\"federation_known\":0}").contains("no other servers"), "empty");
    }

    static void testHkdfVector() {
        // RFC 5869 A.1
        byte[] okm = Crypto.hkdf(Bytes.unhex("000102030405060708090a0b0c"),
                Bytes.unhex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"), Bytes.unhex("f0f1f2f3f4f5f6f7f8f9"), 42);
        eq(Bytes.hex(okm), "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", "hkdf");
    }

    static void testKeys() {
        byte[] a = Keys.parse("correct horse battery staple", "mesh");
        byte[] b = Keys.parse(" correct horse battery staple ", "mesh");
        check(Arrays.equals(a, b), "passphrase deterministic");
        check(!Arrays.equals(a, Keys.parse("correct horse battery staple", "talkgroup")), "purpose separates");
        String gen = Keys.generate();
        eq(Keys.parse(gen, "mesh").length, 32, "generated key");
        String hex = Bytes.hex(Keys.parse(gen, "mesh"));
        check(Arrays.equals(Keys.parse(hex, "mesh"), Keys.parse(gen, "mesh")), "hex == base64");
        Keys.Talkgroup t1 = Keys.Talkgroup.fromText("Local", gen), t2 = Keys.Talkgroup.fromText("Other name", gen);
        check(Arrays.equals(t1.tag, t2.tag), "tag depends on key only");
    }

    static Identity ident() {
        return Identity.create(CURVE);
    }

    static void testIdentityPersistence() throws Exception {
        Identity a = ident();
        Identity b = Identity.deserialize(CURVE, a.serialize());
        check(Arrays.equals(a.nodeId, b.nodeId), "node id");
        check(Arrays.equals(a.currentPrekeyPublic(), b.currentPrekeyPublic()), "prekey");
        // Rotation keeps old prekeys for the retention period, then erases them.
        long now = System.currentTimeMillis();
        long first = a.currentPrekeyId();
        a.rotateIfNeeded(now + 2 * Identity.ROTATE_MS);
        check(a.currentPrekeyId() != first && a.prekeyPrivate(first) != null, "kept old prekey");
        a.rotateIfNeeded(now + 30 * Identity.ROTATE_MS);
        check(a.prekeyPrivate(first) == null, "old prekey erased");
    }

    static void testAnnounce() throws Exception {
        Keys.Mesh mesh = Keys.Mesh.fromText("mesh-one");
        Identity a = ident();
        Keys.Talkgroup tg = Keys.Talkgroup.fromText("Local", "tg-local");
        Frame f = Announce.build(a, mesh, "Alice ✓", List.of(tg.tag), 1, 1234);
        Frame g = Frame.decode(f.encode());
        Announce p = Announce.parse(g, mesh, CURVE);
        eq(p.name, "Alice ✓", "name");
        check(Arrays.equals(p.tags.get(0), tg.tag), "tag");
        check(Arrays.equals(p.prekeyPublic, a.currentPrekeyPublic()), "prekey");
        try {
            Announce.parse(g, Keys.Mesh.fromText("mesh-two"), CURVE);
            throw new AssertionError("other mesh key opened announce");
        } catch (MeshException expected) {
        }
        g.body[g.body.length - 1] ^= 1;
        try {
            Announce.parse(g, mesh, CURVE);
            throw new AssertionError("tampered announce accepted");
        } catch (MeshException expected) {
        }
    }

    static void testSealGroupAndPrivate() throws Exception {
        Keys.Talkgroup tg = Keys.Talkgroup.fromText("Ops", "ops-key");
        Identity sender = ident();
        List<Identity> members = new ArrayList<>();
        List<Seal.Recipient> rc = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Identity m = ident();
            members.add(m);
            rc.add(new Seal.Recipient(m.nodeId, m.currentPrekeyId(), m.currentPrekeyPublic()));
        }
        byte[] key = Crypto.random(32);
        byte[] sid = Crypto.random(8);
        List<Frame> frames = Seal.build(CURVE, sender, Frame.VOICE_KEY, Frame.FLAG_GROUP, tg.tag, tg.key, sid, key,
                Bytes.utf8("meta"), rc);
        eq(frames.size(), 2, "chunks");
        for (Identity m : members) {
            Seal.Opened got = null;
            for (Frame f : frames) {
                Seal.Opened o = Seal.open(CURVE, m, Frame.decode(f.encode()), tg.key);
                if (o != null) got = o;
            }
            check(got != null && Arrays.equals(got.contentKey, key), "member opens");
            eq(new String(got.payload, StandardCharsets.UTF_8), "meta", "payload");
        }
        // Right identity but wrong talkgroup key: can't unwrap.
        try {
            for (Frame f : frames) Seal.open(CURVE, members.get(0), f, Keys.Talkgroup.fromText("x", "other").key);
            throw new AssertionError("opened with wrong talkgroup key");
        } catch (MeshException expected) {
        }
        // Not a recipient: null.
        check(Seal.open(CURVE, ident(), frames.get(0), tg.key) == null, "outsider gets nothing");
        // Forged sender: signature check fails.
        Frame f = frames.get(0);
        Frame forged = new Frame(f.type, 0, f.flags, f.packetId, ident().nodeId, f.dst, f.body);
        try {
            Seal.open(CURVE, members.get(0), forged, tg.key);
            throw new AssertionError("forged sender accepted");
        } catch (MeshException expected) {
        }
    }

    // ------------------------------------------------------------------ live nodes

    static final class Probe implements MeshNode.Listener {
        final String name;
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        final BlockingQueue<MeshNode.Message> messages = new LinkedBlockingQueue<>();
        volatile int audio;

        Probe(String name) {
            this.name = name;
        }

        @Override
        public void onRxStart(MeshNode.RxStream s) {
            events.add("start:" + s.fromName + ":" + (s.talkgroup == null ? "private" : s.talkgroup.name));
        }

        @Override
        public void onRxAudio(MeshNode.RxStream s, int seq, byte[] payload) {
            audio++;
            events.add("audio:" + new String(payload, StandardCharsets.UTF_8));
        }

        @Override
        public void onRxEnd(MeshNode.RxStream s) {
            events.add("end:" + s.fromName);
        }

        @Override
        public void onMessage(MeshNode.Message m) {
            messages.add(m);
        }

        @Override
        public void log(String msg) {
            if (System.getenv("MESH_TEST_VERBOSE") != null) System.out.println("  [" + name + "] " + msg);
        }

        String next(long ms) throws InterruptedException {
            return events.poll(ms, TimeUnit.MILLISECONDS);
        }

        void expect(String prefix, long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                String e = next(end - System.currentTimeMillis());
                if (e != null && e.startsWith(prefix)) return;
            }
            throw new AssertionError(name + ": no event " + prefix);
        }

        void expectNothing(long ms) throws InterruptedException {
            String e = next(ms);
            if (e != null) throw new AssertionError(name + ": unexpected " + e);
        }
    }

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    static final List<Process> SERVERS = new ArrayList<>();

    /** Starts the Go server (plain HTTP on localhost). @return base URL */
    static String startServer(String id, String fedSecret, String peers) throws Exception {
        String bin = System.getenv("PTT_COORD_SERVER");
        if (bin == null || !new File(bin).canExecute()) throw new Skip("PTT_COORD_SERVER not set");
        int port = freePort();
        int udp = freePort();
        ProcessBuilder pb = new ProcessBuilder(bin);
        pb.environment().put("LISTEN", "127.0.0.1:" + port);
        pb.environment().put("UDP_LISTEN", "127.0.0.1:" + udp);
        pb.environment().put("SERVER_ID", id);
        pb.environment().put("PUBLIC_URL", "http://127.0.0.1:" + port);
        pb.environment().put("PING_INTERVAL", "10");
        if (fedSecret != null) pb.environment().put("FED_SECRET", fedSecret);
        if (peers != null) pb.environment().put("FED_PEERS", peers);
        pb.redirectErrorStream(true);
        pb.redirectOutput(System.getenv("MESH_TEST_VERBOSE") != null ? ProcessBuilder.Redirect.INHERIT
                : ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        SERVERS.add(p);
        String url = "http://127.0.0.1:" + port;
        for (int i = 0; i < 50; i++) {
            if (MeshNode.ping(new ServerConfig(url)) != Long.MAX_VALUE) return url;
            Thread.sleep(100);
        }
        throw new AssertionError("server didn't start");
    }

    static final String MESH = "test mesh passphrase";
    static final Keys.Talkgroup LOCAL = Keys.Talkgroup.fromText("Local", "local-key");
    static final Keys.Talkgroup RADIO = Keys.Talkgroup.fromText("Radio", "radio-key");

    static MeshNode node(Probe p, List<Keys.Talkgroup> tgs, List<String> servers, List<InetSocketAddress> statics,
                         int udpPort, Identity ident) {
        MeshConfig.Builder b = new MeshConfig.Builder(Keys.Mesh.fromText(MESH)).name(p.name).udpPort(udpPort)
                .lanDiscovery(false);
        for (Keys.Talkgroup t : tgs) b.talkgroup(t);
        for (String s : servers) b.server(new ServerConfig(s));
        for (InetSocketAddress a : statics) b.staticPeer(a);
        MeshNode n = new MeshNode(CURVE, ident != null ? ident : ident(), b.build());
        n.addListener(p);
        n.start();
        return n;
    }

    static void waitFor(java.util.function.BooleanSupplier c, long ms, String what) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("timeout: " + what);
            Thread.sleep(50);
        }
    }

    static boolean knows(MeshNode n, MeshNode other) {
        Peer p = n.peer(other.identity().nodeId);
        return p != null && p.isOnline();
    }

    static void talk(MeshNode n, Keys.Talkgroup tg, String... packets) throws InterruptedException {
        MeshNode.TxStream s = n.startTalk(MeshNode.Target.talkgroup(tg), 1, 16000, 20);
        for (String p : packets) {
            s.send(Bytes.utf8(p));
            Thread.sleep(40);
        }
        s.end();
    }

    static void testServerGroupAndPrivate() throws Exception {
        String url = startServer("s1", null, null);
        Probe pa = new Probe("A"), pb = new Probe("B"), pc = new Probe("C");
        MeshNode a = node(pa, List.of(LOCAL, RADIO), List.of(url), List.of(), 0, null);
        MeshNode b = node(pb, List.of(LOCAL), List.of(url), List.of(), 0, null);
        MeshNode c = node(pc, List.of(RADIO), List.of(url), List.of(), 0, null);
        waitFor(() -> knows(a, b) && knows(a, c) && knows(b, a) && knows(c, a), 5000, "announces via server");
        eq(a.peer(b.identity().nodeId).via, Peer.Via.SERVER, "via server");
        waitFor(() -> a.peer(b.identity().nodeId).route().startsWith("Through server ")
                && a.peer(b.identity().nodeId).sameServer, 3000, "same-server route");
        eq(a.peersIn(LOCAL).size(), 1, "talkgroup members");

        talk(a, LOCAL, "one", "two", "three");
        pb.expect("start:A:Local", 3000);
        pb.expect("audio:one", 2000);
        pb.expect("audio:three", 2000);
        pb.expect("end:A", 3000);
        pc.expectNothing(500); // not in Local

        // Private call B -> C (no talkgroup in common).
        MeshNode.TxStream s = b.startTalk(MeshNode.Target.peer(c.identity().nodeId), 1, 16000, 20);
        s.send(Bytes.utf8("psst"));
        s.end();
        pc.expect("start:B:private", 3000);
        pc.expect("audio:psst", 2000);
        pa.expectNothing(500);

        // Group message.
        eq(a.sendMessage(MeshNode.Target.talkgroup(RADIO), Bytes.utf8("hello radio")), 1, "recipients");
        MeshNode.Message m = pc.messages.poll(3, TimeUnit.SECONDS);
        check(m != null && new String(m.payload, StandardCharsets.UTF_8).equals("hello radio"), "group message");
        check(pb.messages.poll(300, TimeUnit.MILLISECONDS) == null, "B not in Radio");
        a.stop();
        b.stop();
        c.stop();
    }

    static void testStoreAndForwardPrivateMessage() throws Exception {
        String url = startServer("s2", null, null);
        Probe pa = new Probe("A"), pd = new Probe("D");
        Identity did = ident();
        MeshNode d = node(pd, List.of(), List.of(url), List.of(), 0, did);
        MeshNode a = node(pa, List.of(), List.of(url), List.of(), 0, null);
        waitFor(() -> a.peer(did.nodeId) != null, 5000, "A learns D");
        d.stop();
        waitFor(() -> !a.peer(did.nodeId).isOnline(), 5000, "D offline");
        eq(a.sendMessage(MeshNode.Target.peer(did.nodeId), Bytes.utf8("while you were out")), 1, "sealed");
        Thread.sleep(300);
        Probe pd2 = new Probe("D");
        MeshNode d2 = node(pd2, List.of(), List.of(url), List.of(), 0, Identity.deserialize(CURVE, did.serialize()));
        MeshNode.Message m = pd2.messages.poll(5, TimeUnit.SECONDS);
        check(m != null && new String(m.payload, StandardCharsets.UTF_8).equals("while you were out"), "stored message delivered");
        a.stop();
        d2.stop();
    }

    static void testFederatedServers() throws Exception {
        String s1 = startServer("fed1", "fs", null);
        String s2 = startServer("fed2", "fs", s1);
        Probe pa = new Probe("A"), pb = new Probe("B");
        MeshNode a = node(pa, List.of(LOCAL), List.of(s1), List.of(), 0, null);
        MeshNode b = node(pb, List.of(LOCAL), List.of(s2), List.of(), 0, null);
        waitFor(() -> knows(a, b) && knows(b, a), 10000, "peers across federation");
        // Each sees the other is on the other server: "Through server <its server> → <peer's server>".
        String s1Name = new ServerConfig(s1).name, s2Name = new ServerConfig(s2).name;
        waitFor(() -> ("Through server " + s1Name + " → fed2").equals(a.peer(b.identity().nodeId).route()), 5000,
                "route A->B (" + a.peer(b.identity().nodeId).route() + ")");
        waitFor(() -> ("Through server " + s2Name + " → fed1").equals(b.peer(a.identity().nodeId).route()), 5000,
                "route B->A");
        talk(a, LOCAL, "across");
        pb.expect("audio:across", 3000);
        // B learns about server 1 through federation gossip.
        waitFor(() -> !b.learnedServers().isEmpty(), 3000, "learned servers");
        a.stop();
        b.stop();
    }

    static void testServerFailover() throws Exception {
        String dead = "http://127.0.0.1:" + freePort();
        String live = startServer("live", null, null);
        Probe pa = new Probe("A"), pb = new Probe("B");
        MeshNode a = node(pa, List.of(LOCAL), List.of(dead, live), List.of(), 0, null);
        MeshNode b = node(pb, List.of(LOCAL), List.of(live), List.of(), 0, null);
        waitFor(() -> a.serverState() == MeshNode.ServerState.ONLINE, 10000, "failover to live server");
        waitFor(() -> knows(b, a), 5000, "peers");
        talk(a, LOCAL, "fo");
        pb.expect("audio:fo", 3000);
        a.stop();
        b.stop();
    }

    static void testLanLinksWithoutServer() throws Exception {
        int pA = freePort(), pB = freePort();
        Probe pa = new Probe("A"), pb = new Probe("B");
        InetSocketAddress addrB = new InetSocketAddress("127.0.0.1", pB);
        MeshNode a = node(pa, List.of(LOCAL), List.of(), List.of(addrB), pA, null);
        MeshNode b = node(pb, List.of(LOCAL), List.of(), List.of(), pB, null);
        waitFor(() -> knows(a, b) && knows(b, a), 5000, "UDP link + announces");
        talk(b, LOCAL, "direct");
        pa.expect("audio:direct", 3000);
        check(a.sendMessage(MeshNode.Target.peer(b.identity().nodeId), Bytes.utf8("dm")) == 1, "dm sealed");
        MeshNode.Message m = pb.messages.poll(3, TimeUnit.SECONDS);
        check(m != null, "dm over UDP");
        a.stop();
        b.stop();
    }

    /** Every configured server is down: the radios must still talk over their direct link. */
    static void testDeadServerStillP2P() throws Exception {
        String dead = "http://127.0.0.1:" + freePort();
        int pA = freePort(), pB = freePort();
        Probe pa = new Probe("A"), pb = new Probe("B");
        MeshNode b = node(pb, List.of(LOCAL), List.of(dead), List.of(), pB, null);
        MeshNode a = node(pa, List.of(LOCAL), List.of(dead), List.of(new InetSocketAddress("127.0.0.1", pB)), pA, null);
        waitFor(() -> knows(a, b) && knows(b, a), 8000, "direct link despite dead server");
        check(a.serverState() != MeshNode.ServerState.ONLINE, "server really is down");
        check(a.isConnected(), "connected through the link");
        talk(a, LOCAL, "no-server");
        pb.expect("audio:no-server", 3000);
        check(b.sendMessage(MeshNode.Target.peer(a.identity().nodeId), Bytes.utf8("dm")) == 1, "dm");
        check(pa.messages.poll(3, TimeUnit.SECONDS) != null, "dm without server");
        a.stop();
        b.stop();
    }

    /** A has no internet (LAN only), B bridges LAN and server, C is server only. */
    static void testRelayBridge() throws Exception {
        String url = startServer("bridge", null, null);
        int pA = freePort(), pB = freePort();
        Probe pa = new Probe("A"), pb = new Probe("B"), pc = new Probe("C");
        MeshNode b = node(pb, List.of(LOCAL), List.of(url), List.of(), pB, null);
        MeshNode a = node(pa, List.of(LOCAL), List.of(), List.of(new InetSocketAddress("127.0.0.1", pB)), pA, null);
        MeshNode c = node(pc, List.of(LOCAL), List.of(url), List.of(), 0, null);
        waitFor(() -> knows(c, a) && knows(a, c), 8000, "A and C learn each other through B");
        eq(c.peer(a.identity().nodeId).via, Peer.Via.RELAY, "C reaches A through B's relay");
        eq(a.peer(c.identity().nodeId).via, Peer.Via.RELAY, "A reaches C through B's relay");
        talk(a, LOCAL, "relayed-up");
        pc.expect("audio:relayed-up", 3000);
        pb.expect("audio:relayed-up", 3000);
        talk(c, LOCAL, "relayed-down");
        pa.expect("audio:relayed-down", 3000);
        a.stop();
        b.stop();
        c.stop();
    }
}
