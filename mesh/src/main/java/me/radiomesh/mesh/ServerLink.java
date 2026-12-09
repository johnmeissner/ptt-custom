package me.radiomesh.mesh;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** One WebSocket session with a coordination server (see PROTOCOL.md, "Server protocol"). */
final class ServerLink implements Link {
    static final int C_HELLO = 0x01, C_SUBSCRIBE = 0x02, C_FRAME = 0x03;
    static final int S_CHALLENGE = 0x81, S_WELCOME = 0x82, S_PRESENCE = 0x83, S_JOINED = 0x84,
            S_LEFT = 0x85, S_FRAME = 0x86, S_ERROR = 0x87, S_SERVERS = 0x88, S_WHERE = 0x89;

    interface Callback {
        void onServerUp(ServerLink link);

        void onServerDown(ServerLink link, String reason, boolean fatal);

        void onServerFrame(ServerLink link, byte[] frame);

        /** snapshot: full list; otherwise a join (joined=true) or leave of one node. */
        void onPresence(ServerLink link, List<byte[]> nodes, boolean snapshot, boolean joined);

        void onServers(ServerLink link, List<String> urls);

        /** Which server each of these nodes is connected to (node hex -> server ID). */
        default void onWhere(ServerLink link, java.util.Map<String, String> where) {
        }
    }

    final ServerConfig config;
    private final Identity id;
    private final Keys.Mesh mesh;
    private final Callback cb;
    private volatile WsClient ws;
    private volatile boolean up;
    private volatile boolean stopped;
    volatile String serverId = "";
    volatile int udpPort;
    volatile int pingIntervalSec;
    private Thread thread;

    ServerLink(ServerConfig config, Identity id, Keys.Mesh mesh, Callback cb) {
        this.config = config;
        this.id = id;
        this.mesh = mesh;
        this.cb = cb;
    }

    void start() {
        thread = new Thread(this::run, "mesh-server");
        thread.setDaemon(true);
        thread.start();
    }

    private void run() {
        String reason = "closed";
        boolean fatal = false;
        try {
            ws = WsClient.connect(config.wsUri(), config.pinSha256, 15000);
            byte[] ch = ws.read();
            if (ch.length < 33 || (ch[0] & 0xFF) != S_CHALLENGE) throw new IOException("no challenge");
            byte[] challenge = Arrays.copyOfRange(ch, 1, 33);
            byte[] sig = id.sign(Bytes.concat(Bytes.utf8("PTTSRV1"), challenge, mesh.networkId, id.nodeId));
            byte[] token = Bytes.utf8Truncate(config.token, 255);
            ws.send(new Bytes.Writer().u8(C_HELLO).u8(1).raw(mesh.networkId).raw(id.edPublic).raw(sig)
                    .u8(token.length).raw(token).bytes());
            while (!stopped) {
                byte[] m = ws.read();
                if (m.length == 0) continue;
                handle(m);
            }
        } catch (ServerRefused e) {
            reason = e.getMessage();
            fatal = true;
        } catch (IOException | MeshException | RuntimeException e) {
            reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            boolean wasUp = up;
            up = false;
            WsClient w = ws;
            if (w != null) w.close();
            if (!stopped || wasUp) cb.onServerDown(this, reason, fatal);
        }
    }

    private static final class ServerRefused extends IOException {
        ServerRefused(String m) {
            super(m);
        }
    }

    private void handle(byte[] m) throws IOException, MeshException {
        Bytes.Reader r = new Bytes.Reader(m, 1, m.length - 1);
        switch (m[0] & 0xFF) {
            case S_WELCOME:
                serverId = r.str8();
                pingIntervalSec = r.u16();
                udpPort = r.u16();
                up = true;
                cb.onServerUp(this);
                break;
            case S_ERROR:
                int code = r.u8();
                throw new ServerRefused(new String(r.rest(), java.nio.charset.StandardCharsets.UTF_8)
                        + " (" + code + ")");
            case S_PRESENCE: {
                int n = r.u16();
                List<byte[]> nodes = new ArrayList<>();
                for (int i = 0; i < n; i++) nodes.add(r.raw(16));
                cb.onPresence(this, nodes, true, true);
                break;
            }
            case S_JOINED:
            case S_LEFT: {
                List<byte[]> one = new ArrayList<>();
                one.add(r.raw(16));
                cb.onPresence(this, one, false, (m[0] & 0xFF) == S_JOINED);
                break;
            }
            case S_FRAME:
                cb.onServerFrame(this, r.rest());
                break;
            case S_SERVERS: {
                int n = r.u8();
                List<String> urls = new ArrayList<>();
                for (int i = 0; i < n; i++) urls.add(r.str8());
                cb.onServers(this, urls);
                break;
            }
            case S_WHERE: {
                int n = r.u16();
                java.util.Map<String, String> where = new java.util.HashMap<>();
                for (int i = 0; i < n; i++) {
                    String node = Bytes.hex(r.raw(16));
                    where.put(node, r.str8());
                }
                cb.onWhere(this, where);
                break;
            }
            default:
                break; // newer server: ignore unknown messages
        }
    }

    void subscribe(List<byte[]> tags) {
        Bytes.Writer w = new Bytes.Writer().u8(C_SUBSCRIBE).u8(Math.min(255, tags.size()));
        for (int i = 0; i < Math.min(255, tags.size()); i++) w.raw(tags.get(i));
        sendRaw(w.bytes());
    }

    private boolean sendRaw(byte[] b) {
        WsClient w = ws;
        if (w == null || !up) return false;
        try {
            w.send(b);
            return true;
        } catch (IOException e) {
            w.close(); // the reader thread reports the failure
            return false;
        }
    }

    @Override
    public boolean send(byte[] frame) {
        byte[] b = new byte[frame.length + 1];
        b[0] = C_FRAME;
        System.arraycopy(frame, 0, b, 1, frame.length);
        return sendRaw(b);
    }

    void stop() {
        stopped = true;
        WsClient w = ws;
        if (w != null) w.close();
    }

    @Override
    public Kind kind() {
        return Kind.SERVER;
    }

    @Override
    public byte[] peer() {
        return null;
    }

    @Override
    public boolean isUp() {
        return up;
    }

    @Override
    public String describe() {
        return config.name;
    }
}
