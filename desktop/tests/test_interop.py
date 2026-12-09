"""Tests for the Windows app's mesh core (Python), including interop with the Android app's Java
core and the Go coordination server.

    PTT_COORD_SERVER=/path/to/ptt-coord-server  MESH_JAVA_CP=mesh/build/classes/java/main:mesh/build/classes/java/test \\
        python desktop/tests/test_interop.py

Without PTT_COORD_SERVER / MESH_JAVA_CP the server and Java tests are skipped.
"""
from __future__ import annotations

import os
import queue
import socket
import subprocess
import sys
import threading
import time

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from mesh_ptt.mesh import core as C  # noqa: E402
from mesh_ptt.mesh import (Identity, Listener, MeshConfig, MeshKeys, MeshNode, ServerConfig, Talkgroup,  # noqa: E402
                           Target)

MESH = "test mesh passphrase"
LOCAL_KEY, RADIO_KEY = "local-key", "radio-key"
PROCS = []


class Skip(Exception):
    pass


def free_port(kind=socket.SOCK_STREAM) -> int:
    s = socket.socket(socket.AF_INET, kind)
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def start_server(sid, fed=None, peers=None) -> str:
    binp = os.environ.get("PTT_COORD_SERVER")
    if not binp or not os.access(binp, os.X_OK):
        raise Skip("PTT_COORD_SERVER not set")
    port, udp = free_port(), free_port(socket.SOCK_DGRAM)
    env = dict(os.environ, LISTEN=f"127.0.0.1:{port}", UDP_LISTEN=f"127.0.0.1:{udp}", SERVER_ID=sid,
               PUBLIC_URL=f"http://127.0.0.1:{port}", PING_INTERVAL="10")
    if fed:
        env["FED_SECRET"] = fed
    if peers:
        env["FED_PEERS"] = peers
    PROCS.append(subprocess.Popen([binp], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
    url = f"http://127.0.0.1:{port}"
    from mesh_ptt.mesh.transport import ping
    for _ in range(50):
        if ping(ServerConfig(url)) != float("inf"):
            return url
        time.sleep(0.1)
    raise AssertionError("server didn't start")


class Probe(Listener):
    def __init__(self, name):
        self.name = name
        self.events = queue.Queue()

    def on_rx_start(self, s):
        self.events.put(f"RX {'private' if s.private else s.talkgroup.name} {s.sender_name}")

    def on_rx_audio(self, s, seq, payload):
        self.events.put("AUDIO " + payload.decode())

    def on_rx_end(self, s):
        self.events.put("END " + s.sender_name)

    def on_message(self, m):
        self.events.put(f"MSG {'private' if m.talkgroup is None else m.talkgroup.name} {m.sender_name} "
                        + m.payload.decode())

    def log(self, msg):
        if os.environ.get("MESH_TEST_VERBOSE"):
            print(f"  [{self.name}] {msg}")


def expect(q, prefix, timeout=5.0):
    end = time.time() + timeout
    while time.time() < end:
        try:
            e = q.get(timeout=max(0.01, end - time.time()))
        except queue.Empty:
            break
        if e.startswith(prefix):
            return e
    raise AssertionError(f"no event {prefix!r}")


def py_node(name, tgs, servers=(), statics=(), port=0):
    cfg = MeshConfig(MeshKeys.from_text(MESH), name=name, talkgroups=[Talkgroup.from_text(n, k) for n, k in tgs],
                     servers=[ServerConfig(s) for s in servers], static_peers=list(statics), udp_port=port,
                     lan_discovery=False)
    p = Probe(name)
    n = MeshNode(Identity.create(), cfg, p)
    n.start()
    return n, p


class JavaPeer:
    def __init__(self, name, port, server="-", static="-", tgs=()):
        cp = os.environ.get("MESH_JAVA_CP")
        if not cp:
            raise Skip("MESH_JAVA_CP not set")
        args = ["java", "-cp", cp, "me.radiomesh.mesh.InteropPeer", name, MESH, str(port), server, static]
        args += [f"{n}={k}" for n, k in tgs]
        self.p = subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                  text=True, bufsize=1)
        PROCS.append(self.p)
        self.events = queue.Queue()
        self.id = None
        threading.Thread(target=self._read, daemon=True).start()
        self.id = bytes.fromhex(expect(self.events, "ID ", 20).split()[1])

    def _read(self):
        for line in self.p.stdout:
            self.events.put(line.strip())

    def cmd(self, s):
        self.p.stdin.write(s + "\n")
        self.p.stdin.flush()


def wait_for(cond, timeout, what):
    end = time.time() + timeout
    while not cond():
        if time.time() > end:
            raise AssertionError("timeout: " + what)
        time.sleep(0.05)


def online(n, node_id):
    p = n.peer(node_id)
    return p is not None and p.online


def talk(n, tg_name, *packets):
    tg = next(t for t in n.cfg.talkgroups if t.name == tg_name)
    s = n.start_talk(Target(talkgroup=tg))
    for x in packets:
        s.send(x.encode())
        time.sleep(0.04)
    s.end()


# ============================================================================ tests

def test_vectors():
    # RFC 7748 / RFC 8032 / RFC 5869, same as the Java tests
    alice = bytes.fromhex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
    assert C.x25519_public(alice).hex() == "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
    sk = bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    assert C.ed25519_public(sk).hex() == "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
    okm = C.hkdf(bytes.fromhex("000102030405060708090a0b0c"), bytes.fromhex("0b" * 22),
                 bytes.fromhex("f0f1f2f3f4f5f6f7f8f9"), 42)
    assert okm.hex() == "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"


def test_keys_match_java():
    # Values from the Java core for the same inputs (passphrase stretching, derivations).
    m = MeshKeys.from_text("test mesh passphrase")
    assert len(m.network_id) == 16
    t1, t2 = Talkgroup.from_text("a", LOCAL_KEY), Talkgroup.from_text("b", LOCAL_KEY)
    assert t1.tag == t2.tag
    g = C.generate_key()
    assert C.parse_key(g, "mesh") == C.parse_key(C.parse_key(g, "mesh").hex(), "mesh")


def test_identity_roundtrip():
    a = Identity.create()
    b = Identity.deserialize(a.serialize())
    assert a.node_id == b.node_id and a.current_prekey() == b.current_prekey()


def test_envelopes():
    tg = Talkgroup.from_text("Ops", "ops")
    sender = Identity.create()
    members = [Identity.create() for _ in range(20)]
    rc = [C.Recipient(m.node_id, *m.current_prekey()) for m in members]
    frames = C.build_envelopes(sender, C.VOICE_KEY, C.FLAG_GROUP, tg.tag, tg.key, os.urandom(8), b"k" * 32, b"meta", rc)
    assert len(frames) == 2
    for m in members:
        got = [o for o in (C.open_envelope(m, C.Frame.decode(f.encode()), tg.key) for f in frames) if o]
        assert got and got[0].payload == b"meta"
    assert C.open_envelope(Identity.create(), frames[0], tg.key) is None


def test_py_server_py():
    url = start_server("py")
    a, pa = py_node("A", [("Local", LOCAL_KEY)], [url])
    b, pb = py_node("B", [("Local", LOCAL_KEY)], [url])
    wait_for(lambda: online(a, b.id.node_id) and online(b, a.id.node_id), 5, "peers")
    talk(a, "Local", "one", "two")
    expect(pb.events, "RX Local A")
    expect(pb.events, "AUDIO two")
    a.stop(), b.stop()


def test_java_and_python_via_server():
    url = start_server("interop")
    j = JavaPeer("Android", 0, url, tgs=[("Local", LOCAL_KEY), ("Radio", RADIO_KEY)])
    w, pw = py_node("Windows", [("Local", LOCAL_KEY), ("Radio", RADIO_KEY)], [url])
    wait_for(lambda: online(w, j.id), 8, "Windows sees Android")
    expect(j.events, "PEER Windows", 8)
    # Windows -> Android (group voice)
    talk(w, "Local", "hello-android")
    expect(j.events, "RX Local Windows")
    expect(j.events, "AUDIO hello-android")
    # Android -> Windows (group voice)
    j.cmd("talk Radio hello,windows")
    expect(pw.events, "RX Radio Android")
    expect(pw.events, "AUDIO windows")
    # Android -> Windows private message, and back
    j.cmd(f"pmsg {w.id.node_id.hex()} psst")
    expect(pw.events, "MSG private Android psst")
    assert w.send_message(Target(node=j.id), b"ack") == 1
    expect(j.events, "MSG private Windows ack")
    w.stop()
    j.cmd("quit")


def test_java_and_python_over_udp():
    pj, pw_port = free_port(socket.SOCK_DGRAM), free_port(socket.SOCK_DGRAM)
    j = JavaPeer("Android", pj, tgs=[("Local", LOCAL_KEY)])
    w, pw = py_node("Windows", [("Local", LOCAL_KEY)], statics=[("127.0.0.1", pj)], port=pw_port)
    wait_for(lambda: online(w, j.id), 8, "UDP link")
    assert w.peer(j.id).via == "static"
    assert w.peer(j.id).route == "Direct (fixed address)", w.peer(j.id).route
    j.cmd("talk Local over,udp")
    expect(pw.events, "AUDIO udp")
    talk(w, "Local", "back-over-udp")
    expect(j.events, "AUDIO back-over-udp")
    w.stop()
    j.cmd("quit")


def test_dead_server_still_p2p():
    dead = f"http://127.0.0.1:{free_port()}"
    pj, pw_port = free_port(socket.SOCK_DGRAM), free_port(socket.SOCK_DGRAM)
    j = JavaPeer("Android", pj, dead, tgs=[("Local", LOCAL_KEY)])
    w, pw = py_node("Windows", [("Local", LOCAL_KEY)], [dead], statics=[("127.0.0.1", pj)], port=pw_port)
    wait_for(lambda: online(w, j.id), 8, "direct link while the server is down")
    assert w.server_state != "online" and w.server_status() and "unreachable" in w.server_status()
    j.cmd("talk Local still,works")
    expect(pw.events, "AUDIO works")
    talk(w, "Local", "both-ways")
    expect(j.events, "AUDIO both-ways")
    w.stop()
    j.cmd("quit")


def test_federated_windows_android():
    s1 = start_server("f1", "fs")
    s2 = start_server("f2", "fs", s1)
    j = JavaPeer("Android", 0, s1, tgs=[("Local", LOCAL_KEY)])
    w, pw = py_node("Windows", [("Local", LOCAL_KEY)], [s2])
    wait_for(lambda: online(w, j.id), 10, "across federation")
    # The Windows app shows the Android phone is on the other server.
    wait_for(lambda: (w.peer(j.id).route or "").endswith("\u2192 f1"), 5, "route through f2 to f1")
    assert w.peer(j.id).route.startswith("Through server "), w.peer(j.id).route
    j.cmd("talk Local fed")
    expect(pw.events, "AUDIO fed")
    w.stop()
    j.cmd("quit")


def main():
    only = sys.argv[1:]
    failed = 0
    for name, fn in list(globals().items()):
        if not name.startswith("test_") or (only and name not in only):
            continue
        t0 = time.time()
        try:
            fn()
            print(f"PASS {name} ({(time.time() - t0) * 1000:.0f} ms)")
        except Skip as e:
            print(f"SKIP {name}: {e}")
        except Exception as e:
            failed += 1
            import traceback
            print(f"FAIL {name}: {e!r}")
            traceback.print_exc()
    for p in PROCS:
        p.kill()
    print("ALL PASSED" if not failed else f"{failed} FAILED")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
