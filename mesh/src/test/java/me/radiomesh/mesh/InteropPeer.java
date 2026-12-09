package me.radiomesh.mesh;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * A Java mesh node driven over stdin/stdout, for interop tests with the Windows app's Python
 * core (desktop/tests/test_interop.py).
 *
 * <pre>
 * args: name meshKey udpPort serverUrl|- staticPeer|- talkgroupName=key...
 * in:   talk TG p1,p2,…   |  msg TG text  |  pmsg NODEHEX text  |  quit
 * out:  ID hex · PEER name · RX tg|private name · AUDIO text · END name · MSG tg|private from text
 * </pre>
 */
public final class InteropPeer {
    public static void main(String[] a) throws Exception {
        MeshConfig.Builder b = new MeshConfig.Builder(Keys.Mesh.fromText(a[1])).name(a[0])
                .udpPort(Integer.parseInt(a[2])).lanDiscovery(false);
        if (!a[3].equals("-")) b.server(new ServerConfig(a[3]));
        if (!a[4].equals("-")) {
            String[] hp = a[4].split(":");
            b.staticPeer(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])));
        }
        java.util.Map<String, Keys.Talkgroup> tgs = new java.util.HashMap<>();
        for (int i = 5; i < a.length; i++) {
            String[] kv = a[i].split("=", 2);
            Keys.Talkgroup t = Keys.Talkgroup.fromText(kv[0], kv[1]);
            tgs.put(kv[0], t);
            b.talkgroup(t);
        }
        MeshNode n = new MeshNode(new JdkCurve(), Identity.create(new JdkCurve()), b.build());
        n.addListener(new MeshNode.Listener() {
            @Override
            public void onPeersChanged() {
                for (Peer p : n.peers()) if (p.isOnline()) out("PEER " + p.name);
            }

            @Override
            public void onRxStart(MeshNode.RxStream s) {
                out("RX " + (s.talkgroup == null ? "private" : s.talkgroup.name) + " " + s.fromName);
            }

            @Override
            public void onRxAudio(MeshNode.RxStream s, int seq, byte[] p) {
                out("AUDIO " + new String(p, StandardCharsets.UTF_8));
            }

            @Override
            public void onRxEnd(MeshNode.RxStream s) {
                out("END " + s.fromName);
            }

            @Override
            public void log(String msg) {
                if (System.getenv("MESH_TEST_VERBOSE") != null) out("LOG " + msg);
            }

            @Override
            public void onMessage(MeshNode.Message m) {
                out("MSG " + (m.talkgroup == null ? "private" : m.talkgroup.name) + " " + m.fromName + " "
                        + new String(m.payload, StandardCharsets.UTF_8));
            }
        });
        n.start();
        out("ID " + Bytes.hex(n.identity().nodeId));
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null; ) {
            String[] p = line.split(" ", 3);
            switch (p[0]) {
                case "talk": {
                    MeshNode.TxStream s = n.startTalk(MeshNode.Target.talkgroup(tgs.get(p[1])), 1, 16000, 20);
                    for (String x : p[2].split(",")) {
                        s.send(Bytes.utf8(x));
                        Thread.sleep(40);
                    }
                    s.end();
                    break;
                }
                case "msg":
                    n.sendMessage(MeshNode.Target.talkgroup(tgs.get(p[1])), Bytes.utf8(p[2]));
                    break;
                case "pmsg":
                    n.sendMessage(MeshNode.Target.peer(Bytes.unhex(p[1])), Bytes.utf8(p[2]));
                    break;
                case "quit":
                    n.stop();
                    System.exit(0);
                    break;
                default:
                    break;
            }
        }
    }

    static synchronized void out(String s) {
        System.out.println(s);
        System.out.flush();
    }
}
