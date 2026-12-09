"""One PC's place in the mesh (port of the Java MeshNode): links, routing/relaying, presence,
encrypted talkgroup/private voice streams and messages, NAT hole punching for private calls.

All state is touched on one worker thread ("mesh-core"); I/O threads hand work to it.
"""
from __future__ import annotations

import heapq
import itertools
import os
import queue
import socket
import struct
import threading
import time
from dataclasses import dataclass, field
from urllib.parse import urlsplit

from . import core as C
from .transport import ServerConfig, ServerLink, UdpTransport, local_ipv4, ping

DEFAULT_UDP_PORT = 7480
LAN_LINK_TTL = 12 * 60
DIRECT_LINK_TTL = 45
BEACON_INTERVAL = 5 * 60
REANNOUNCE_INTERVAL = 30 * 60
RELAY_HEARD_TTL = 15 * 60
PEER_FORGET = 48 * 3600
RX_TIMEOUT = 1.5
PRIVATE_ACTIVE = 60
ISOLATED_BEACON_INTERVAL = 30

NONE, CONNECTING, ONLINE, RECONNECTING = "none", "connecting", "online", "reconnecting"
VIA_OFFLINE, VIA_SERVER, VIA_LAN, VIA_DIRECT, VIA_STATIC, VIA_RELAY = (
    "offline", "server", "lan", "direct", "static", "relay")


@dataclass
class MeshConfig:
    mesh: C.MeshKeys
    name: str = "PC"
    talkgroups: list = field(default_factory=list)
    servers: list = field(default_factory=list)
    static_peers: list = field(default_factory=list)   # (host, port)
    udp_port: int = DEFAULT_UDP_PORT
    lan_discovery: bool = True
    relay: bool = True
    use_learned_servers: bool = True
    direct_private_calls: bool = True
    prekey_retention_h: int = 24

    def talkgroup_by_tag(self, tag: bytes):
        return next((t for t in self.talkgroups if t.tag == tag), None)


@dataclass
class Peer:
    node_id: bytes
    name: str = ""
    ed_public: bytes = b""
    prekey_id: int = 0
    prekey_public: bytes | None = None
    announced: int = 0           # ms
    tags: list = field(default_factory=list)
    last_heard: float = 0.0
    hops: int = 0
    via: str = VIA_OFFLINE
    path: object = None
    relayed_via_server: float = 0.0
    announce_frame: bytes | None = None
    via_server: str | None = None    # this app's server, when reached through it
    peer_server: str | None = None   # server the peer is connected to (its ID)
    same_server: bool = False
    relay_name: str | None = None    # phone relaying it, if known

    @property
    def route(self) -> str:
        """How this app reaches the peer, in words."""
        if self.via == VIA_LAN:
            return "Local network (direct)"
        if self.via == VIA_STATIC:
            return "Direct (fixed address)"
        if self.via == VIA_DIRECT:
            return "Direct over the internet"
        if self.via == VIA_SERVER:
            if not self.via_server:
                return "Through server"
            if not self.peer_server or self.same_server:
                return f"Through server {self.via_server}"
            return f"Through server {self.via_server} \u2192 {self.peer_server}"
        if self.via == VIA_RELAY:
            if self.relay_name:
                return f"Relayed by {self.relay_name}"
            return f"Relayed by a phone on server {self.via_server}" if self.via_server else "Relayed"
        return "Offline"

    @property
    def online(self) -> bool:
        return self.via != VIA_OFFLINE

    @property
    def short_id(self) -> str:
        return self.node_id[:4].hex()

    @property
    def display_name(self) -> str:
        return self.name.strip() or self.short_id

    def in_talkgroup(self, tag: bytes) -> bool:
        return tag in self.tags

    def copy(self) -> "Peer":
        p = Peer(self.node_id, self.name, self.ed_public, self.prekey_id, self.prekey_public, self.announced,
                 list(self.tags), self.last_heard, self.hops, self.via)
        p.via_server, p.peer_server, p.same_server, p.relay_name = (
            self.via_server, self.peer_server, self.same_server, self.relay_name)
        return p


@dataclass
class RxStream:
    id: str
    sid: bytes
    sender: bytes
    sender_name: str
    talkgroup: object  # core.Talkgroup or None (private)
    key: bytes
    codec: int
    sample_rate: int
    frame_ms: int
    last_rx: float = field(default_factory=time.time)
    seen: set = field(default_factory=set)
    ended: bool = False

    @property
    def private(self) -> bool:
        return self.talkgroup is None


@dataclass
class Message:
    sender: bytes
    sender_name: str
    talkgroup: object
    payload: bytes
    sent_at: int


class Target:
    def __init__(self, talkgroup=None, node: bytes | None = None):
        self.talkgroup, self.node = talkgroup, node

    @property
    def private(self) -> bool:
        return self.node is not None

    @property
    def dst(self) -> bytes:
        return self.node if self.node is not None else self.talkgroup.tag


class TxStream:
    def __init__(self, node: "MeshNode", target: Target):
        self.node, self.target = node, target
        self.sid = os.urandom(8)
        self.key = os.urandom(32)
        self.seq = 0
        self.ended = False
        self.key_frames = []
        self.recipients = -1

    def send(self, payload: bytes):
        self.node._post(lambda: self.node._send_voice(self, payload, False))

    def end(self):
        def f():
            if not self.ended:
                self.node._send_voice(self, b"", True)
                self.ended = True
        self.node._post(f)


class Listener:
    def on_state_changed(self): ...
    def on_peers_changed(self): ...
    def on_rx_start(self, s: RxStream): ...
    def on_rx_audio(self, s: RxStream, seq: int, payload: bytes): ...
    def on_rx_end(self, s: RxStream): ...
    def on_message(self, m: Message): ...
    def on_servers_learned(self, urls: list): ...
    def on_identity_changed(self): ...
    def log(self, msg: str): ...


class MeshNode:
    def __init__(self, ident: C.Identity, cfg: MeshConfig, listener: Listener):
        self.id = ident
        self.cfg = cfg
        self.l = listener
        ident.retention_s = max(1, cfg.prekey_retention_h) * C.ROTATE_S
        self._q: queue.Queue = queue.Queue()
        self._timers: list = []
        self._tc = itertools.count()
        self.running = False
        self.peers: dict = {}
        self._plock = threading.Lock()
        self.server_present: set = set()
        self.server_where: dict = {}   # node hex -> ID of the server it's connected to
        self.seen: dict = {}
        self.rx: dict = {}
        self.early: dict = {}
        self.opened_msgs: dict = {}
        self.private_active: dict = {}
        self.stun_waiting: dict = {}
        self.learned: list = []
        self.udp: UdpTransport | None = None
        self.server: ServerLink | None = None
        self.server_state = NONE
        self.server_error = None
        self.try_order: list = []
        self.try_index = 0
        self.failures = 0
        self._reconnect_at = None
        self.tx: TxStream | None = None
        self.last_beacon = self.last_announce = self.last_reannounce_req = 0.0
        self.reflexive = None
        self.reflexive_at = 0.0
        self.listening = None

    # ================================================================= worker
    def _post(self, fn):
        if self.running:
            self._q.put(fn)

    def _schedule(self, delay: float, fn):
        if self.running:
            self._q.put(("timer", time.monotonic() + delay, fn))

    def _loop(self):
        next_hk = time.monotonic() + 60
        while self.running:
            now = time.monotonic()
            timeout = min([next_hk - now] + [t[0] - now for t in self._timers[:1]])
            try:
                item = self._q.get(timeout=max(0.0, timeout))
            except queue.Empty:
                item = None
            if isinstance(item, tuple) and item and item[0] == "timer":
                heapq.heappush(self._timers, (item[1], next(self._tc), item[2]))
                item = None
            now = time.monotonic()
            due = []
            while self._timers and self._timers[0][0] <= now:
                due.append(heapq.heappop(self._timers)[2])
            if now >= next_hk:
                next_hk = now + 60
                due.append(self._housekeeping)
            for fn in ([item] if item else []) + due:
                try:
                    fn()
                except Exception as e:
                    self._log(f"error: {e!r}")

    def _log(self, s):
        try:
            self.l.log(s)
        except Exception:
            pass

    # ================================================================= lifecycle
    def start(self):
        self.running = True
        threading.Thread(target=self._loop, name="mesh-core", daemon=True).start()

        def init():
            self.udp = UdpTransport(self.id, self.cfg.mesh, self)
            try:
                self.udp.start(self.cfg.udp_port)
                self._log(f"udp port {self.udp.port}")
            except OSError as e:
                self._log(f"udp unavailable: {e}")
                self.udp = None
            self._connect_servers(True)
            self._discover()
            self._schedule(0.5, self._check_rx)
        self._post(init)

    def stop(self):
        def f():
            if self.server:
                self.server.stop()
            self.server = None
            if self.udp:
                self.udp.stop()
            self.server_state = NONE
            self.running = False
            self.l.on_state_changed()
        self._post(f)

    def reconfigure(self, cfg: MeshConfig):
        def f():
            servers_changed = cfg.servers != self.cfg.servers
            self.cfg = cfg
            self.id.retention_s = max(1, cfg.prekey_retention_h) * C.ROTATE_S
            if servers_changed:
                if self.server:
                    self.server.stop()
                self.server = None
                self.failures = 0
                self._connect_servers(True)
            elif self._server_up():
                self.server.subscribe(self._listen_tags())
            self._announce()
            self.l.on_state_changed()
            self.l.on_peers_changed()
        self._post(f)

    def set_listening(self, talkgroups: list):
        tags = [t.tag for t in talkgroups]

        def f():
            self.listening = tags
            if self._server_up():
                self.server.subscribe(tags)
        self._post(f)

    def network_changed(self):
        def f():
            self.reflexive = None
            if not self._server_up():
                self.failures = 0
                self._connect_servers(True)
            self._discover()
        self._post(f)

    # ================================================================= queries
    def is_connected(self) -> bool:
        return self.server_state == ONLINE or self.link_count() > 0

    def link_count(self) -> int:
        return len(self.udp.all_links()) if self.udp else 0

    def server_name(self):
        s = self.server
        return s.config.name if s is not None and s.up else None

    def peer_list(self) -> list:
        with self._plock:
            out = [p.copy() for p in self.peers.values()]
        out.sort(key=lambda p: p.display_name.lower())
        return out

    def peer(self, node: bytes):
        with self._plock:
            p = self.peers.get(node.hex())
            return p.copy() if p else None

    def describe_links(self) -> str:
        s = self.server
        lines = [f"Server: {s.config.name} ({s.server_id})" if s is not None and s.up else f"Server: {self.server_state}"]
        if self.udp:
            lines.append(f"UDP port {self.udp.port}")
            for l in self.udp.all_links():
                p = self.peer(l.node)
                lines.append(f"{p.display_name if p else l.node[:4].hex()}: {l.describe()}")
        return "\n".join(lines)

    # ================================================================= servers
    def server_status(self):
        """None when fine (or no servers configured), else a short description."""
        if not self.cfg.servers or self.server_state == ONLINE:
            return None
        if self.server_state == CONNECTING:
            return "Connecting to the server…"
        why = f": {self.server_error}" if self.server_error else ""
        return f"Server unreachable{why} (retrying) · local mesh OK"

    def _all_servers(self) -> list:
        out = list(self.cfg.servers)
        if self.cfg.use_learned_servers:
            out += [s for s in self.learned if s not in out]
        return out

    def _connect_servers(self, probe: bool):
        servers = self._all_servers()
        self._reconnect_at = None
        if not servers:
            self.server_state = NONE
            self.l.on_state_changed()
            return
        self.server_state = CONNECTING if self.failures == 0 else RECONNECTING
        self.l.on_state_changed()
        if probe and len(servers) > 1:
            def bg():
                rtt = {}
                ts = [threading.Thread(target=lambda s=s: rtt.__setitem__(s, ping(s)), daemon=True) for s in servers]
                for t in ts:
                    t.start()
                for t in ts:
                    t.join(5)
                ordered = sorted(servers, key=lambda s: rtt.get(s, float("inf")))
                self._post(lambda: self._set_order(ordered))
            threading.Thread(target=bg, name="mesh-probe", daemon=True).start()
        else:
            self._set_order(servers)

    def _set_order(self, order):
        self.try_order, self.try_index = order, 0
        self._open_server()

    def _open_server(self):
        if not self.running or not self.try_order:
            return
        sc = self.try_order[self.try_index % len(self.try_order)]
        self._log(f"connecting to {sc.url}")
        self.server = ServerLink(sc, self.id, self.cfg.mesh, self)
        self.server.start()

    def _schedule_reconnect(self):
        self.failures += 1
        self.try_index += 1
        if self.try_index < len(self.try_order):
            delay = 0.3
        else:
            self.try_index = 0
            rnd = self.failures // max(1, len(self.try_order))
            delay = (2, 5, 10, 30, 60)[min(rnd, 4)]
        reprobe = self.try_index == 0
        self.server_state = RECONNECTING
        self.l.on_state_changed()
        token = object()
        self._reconnect_at = token

        def go():
            if self._reconnect_at is not token or self._server_up():
                return
            if reprobe:
                self._connect_servers(True)
            else:
                self._open_server()
        self._schedule(delay, go)

    def _server_up(self) -> bool:
        return self.server is not None and self.server.up

    # ServerLink callbacks (reader thread)
    def on_server_up(self, link):
        def f():
            if link is not self.server:
                link.stop()
                return
            self.failures = 0
            self.server_error = None
            self.server_state = ONLINE
            self._log(f"online via {link.config.name} ({link.server_id})")
            link.subscribe(self._listen_tags())
            self._announce()
            self.l.on_state_changed()
        self._post(f)

    def on_server_down(self, link, reason, fatal):
        def f():
            if link is not self.server:
                return
            self.server = None
            self.server_error = reason
            self._log(f"server {link.config.name} down: {reason}")
            self.server_present.clear()
            self.server_where.clear()
            self._refresh_via()
            self._schedule_reconnect()
        self._post(f)

    def on_server_frame(self, link, frame):
        self._post(lambda: link is self.server and self._on_frame(frame, link))

    def on_presence(self, link, nodes, snapshot, joined):
        def f():
            if link is not self.server:
                return
            if snapshot:
                self.server_present.clear()
                self.server_where.clear()
            for n in nodes:
                (self.server_present.add if joined else self.server_present.discard)(n.hex())
                if not joined:
                    self.server_where.pop(n.hex(), None)
            self._refresh_via()
        self._post(f)

    def on_where(self, link, where):
        def f():
            if link is not self.server:
                return
            self.server_where.update(where)
            self._refresh_via()
        self._post(f)

    def on_servers(self, link, urls):
        def f():
            added = []
            for u in urls:
                s = ServerConfig(u, token=link.config.token, learned=True)
                if s.url and s not in self.cfg.servers and s not in self.learned:
                    self.learned.append(s)
                    added.append(s.url)
            if added:
                self.l.on_servers_learned(added)
        self._post(f)

    def _tags(self):
        return [t.tag for t in self.cfg.talkgroups]

    def _listen_tags(self):
        return self.listening if self.listening is not None else self._tags()

    # ================================================================= UDP
    def _isolated(self) -> bool:
        return not self._server_up() and (not self.udp or not self.udp.all_links())

    def _discover_if_isolated(self):
        self._isolated_retry = False
        if self.running and self._isolated():
            if time.time() - self.last_beacon >= ISOLATED_BEACON_INTERVAL - 1:
                self._discover()
            else:
                self._schedule_isolated()

    def _schedule_isolated(self):
        if getattr(self, "_isolated_retry", False):
            return
        self._isolated_retry = True
        self._schedule(ISOLATED_BEACON_INTERVAL, self._discover_if_isolated)

    def _discover(self):
        if not self.udp:
            return
        self.last_beacon = time.time()
        if self._isolated():
            self._schedule_isolated()  # nobody reachable: look for LAN radios every 30 s
        if self.cfg.lan_discovery:
            self.udp.beacon(DEFAULT_UDP_PORT)
        self._hello_static()
        for d in (2, 8, 30):
            self._schedule(d, self._hello_static)

    def _hello_static(self):
        if not self.udp:
            return
        for host, port in self.cfg.static_peers:
            try:
                ip = socket.gethostbyname(host)
            except OSError:
                continue
            if any(l.addr[0] == ip and l.addr[1] == port for l in self.udp.all_links()):
                continue
            self.udp.hello((ip, port), kind="static")

    def on_link_up(self, link, is_new):
        def f():
            self._log(f"link up: {link.node[:4].hex()} {link.describe()}")
            a = C.build_announce(self.id, self.cfg.mesh, self.cfg.name, self._tags(),
                                 C.FLAG_RELAY if self.cfg.relay else 0, int(time.time() * 1000))
            self._mark_seen(a.packet_id)
            link.send(a.encode())
            if self.cfg.relay:
                cutoff = time.time() * 1000 - PEER_FORGET * 1000
                with self._plock:
                    known = [p.announce_frame for p in self.peers.values()
                             if p.announce_frame and p.announced > cutoff and p.node_id != link.node]
                for k in known:
                    try:
                        fr = C.Frame.decode(k)
                    except C.MeshError:
                        continue
                    if fr.hops + 1 <= C.MAX_HOPS:
                        fr.hops += 1
                        link.send(fr.encode())
            self._refresh_via()
            self.l.on_state_changed()
        self._post(f)

    def on_link_down(self, link):
        def f():
            self._log(f"link down: {link.node[:4].hex()}")
            self._refresh_via()
            self.l.on_state_changed()
        self._post(f)

    def on_udp_frame(self, link, frame):
        self._post(lambda: self._on_frame(frame, link))

    def on_stun_reply(self, nonce, mapped):
        def f():
            self.reflexive, self.reflexive_at = mapped, time.time()
            node = self.stun_waiting.pop(nonce.hex(), None)
            if node is not None:
                self._send_punch_now(node[0], node[1])
        self._post(f)

    # ================================================================= routing
    def _mark_seen(self, pid: bytes) -> bool:
        k = pid.hex()
        if k in self.seen:
            return False
        self.seen[k] = time.time()
        if len(self.seen) > 8192:
            for old in list(self.seen)[:1024]:
                del self.seen[old]
        return True

    def _on_server(self, node: bytes) -> bool:
        return node.hex() in self.server_present

    def _emit(self, f: C.Frame):
        self._mark_seen(f.packet_id)
        b = f.encode()
        links = self.udp.all_links() if self.udp else []
        if f.is_unicast:
            direct = self.udp.link(f.dst) if self.udp else None
            if direct is not None:
                direct.send(b)
                if time.time() - direct.last_data_rx < 20:
                    return
            via_server = self._server_up() and (self._on_server(f.dst) or f.flags & C.FLAG_STORE)
            if self._server_up():
                self.server.send(b)
            with self._plock:
                p = self.peers.get(f.dst.hex())
            if p is not None and p.path is not None and p.path.is_up() and p.path.kind != "server":
                p.path.send(b)
            elif not via_server and direct is None:
                for l in links:
                    l.send(b)
            return
        if self._server_up():
            self.server.send(b)
        for l in links:
            l.send(b)

    def _on_frame(self, data: bytes, src_link):
        try:
            f = C.Frame.decode(data)
        except C.MeshError:
            return
        if f.hops > C.MAX_HOPS or f.src == self.id.node_id:
            return
        if not self._mark_seen(f.packet_id):
            return
        self._heard(f.src, src_link, f.hops)
        try:
            if f.type == C.ANNOUNCE:
                self._on_announce(f, src_link)
            elif f.type == C.VOICE_KEY:
                self._on_voice_key(f)
            elif f.type == C.VOICE:
                self._on_voice(f)
            elif f.type == C.MESSAGE:
                self._on_message(f)
            elif f.type == C.PUNCH and f.dst == self.id.node_id:
                self._on_punch(f)
        except C.MeshError as e:
            self._log(f"dropped {f.type} from {f.src[:4].hex()}: {e}")
        if self.cfg.relay:
            self._relay(f, src_link)

    def _relay(self, f: C.Frame, src_link):
        if f.is_unicast and f.dst == self.id.node_id:
            return
        if f.hops + 1 > C.MAX_HOPS:
            return
        f.hops += 1
        b = f.encode()
        from_server = src_link.kind == "server"
        up = self._server_up()
        src_on_server = up and self._on_server(f.src)
        if not from_server and up and not src_on_server:
            if not f.is_unicast or self._on_server(f.dst) or f.flags & C.FLAG_STORE:
                self.server.send(b)
        if not self.udp:
            return
        to_dst = self.udp.link(f.dst) if f.is_unicast else None
        for l in self.udp.all_links():
            if l is src_link or l.node == f.src:
                continue
            peer_on_server = up and self._on_server(l.node)
            if peer_on_server and (from_server or src_on_server):
                continue
            if f.is_unicast:
                if to_dst is not None and l is not to_dst:
                    continue
                if to_dst is None and up and self._on_server(f.dst):
                    continue
            l.send(b)

    def _heard(self, node, src_link, hops):
        with self._plock:
            p = self.peers.get(node.hex())
            if p is None:
                return
            p.last_heard = time.time()
            if src_link.kind == "server" and hops > 0:
                p.relayed_via_server = p.last_heard
            if src_link.kind != "server" and (p.path is None or not p.path.is_up() or hops <= p.hops):
                p.path, p.hops = src_link, hops

    def _refresh_via(self):
        changed = False
        now = time.time()
        up = self._server_up()
        srv = self.server
        my_server = srv.config.name if srv is not None and up else None
        my_server_id = srv.server_id if srv is not None else None
        with self._plock:
            for p in self.peers.values():
                v = VIA_OFFLINE
                via_server = peer_server = relay = None
                l = self.udp.link(p.node_id) if self.udp else None
                if l is not None:
                    v = l.kind if l.kind in (VIA_LAN, VIA_STATIC) else VIA_DIRECT
                elif up and self._on_server(p.node_id):
                    v = VIA_SERVER
                    via_server = my_server
                    peer_server = self.server_where.get(p.node_id.hex())
                elif p.path is not None and p.path.is_up() and p.path.kind != "server" \
                        and now - p.last_heard < RELAY_HEARD_TTL:
                    v = VIA_RELAY
                    r = self.peers.get(getattr(p.path, "node", b"").hex()) if getattr(p.path, "node", None) else None
                    relay = r.display_name if r else None
                elif up and now - p.relayed_via_server < RELAY_HEARD_TTL:
                    v = VIA_RELAY
                    via_server = my_server
                same = peer_server is not None and peer_server == my_server_id
                new = (v, via_server, peer_server, same, relay)
                if new != (p.via, p.via_server, p.peer_server, p.same_server, p.relay_name):
                    p.via, p.via_server, p.peer_server, p.same_server, p.relay_name = new
                    changed = True
        if changed:
            self.l.on_peers_changed()

    # ================================================================= announces
    def _announce(self):
        self.id.rotate_if_needed(time.time())
        self.last_announce = time.time()
        self._emit(C.build_announce(self.id, self.cfg.mesh, self.cfg.name, self._tags(),
                                    C.FLAG_RELAY if self.cfg.relay else 0, int(self.last_announce * 1000)))

    def _reannounce_soon(self):
        if time.time() - self.last_reannounce_req < 60:
            return
        self.last_reannounce_req = time.time()
        self._announce()

    def _on_announce(self, f, src_link):
        a = C.parse_announce(f, self.cfg.mesh)
        with self._plock:
            p = self.peers.get(a.node_id.hex())
            if p is None:
                p = Peer(a.node_id)
                self.peers[a.node_id.hex()] = p
                changed = True
            else:
                if a.timestamp < p.announced:
                    return
                changed = a.name != p.name or a.tags != p.tags or a.prekey_id != p.prekey_id
            p.name, p.ed_public, p.prekey_id, p.prekey_public = a.name, a.ed_public, a.prekey_id, a.prekey_public
            p.announced, p.tags, p.last_heard = a.timestamp, a.tags, time.time()
            p.announce_frame = f.encode()
            if src_link.kind != "server":
                p.path, p.hops = src_link, f.hops
            elif f.hops > 0:
                p.relayed_via_server = p.last_heard
        self._refresh_via()
        if changed:
            self.l.on_peers_changed()

    # ================================================================= recipients
    def _recipients(self, t: Target) -> list:
        cutoff = time.time() * 1000 - PEER_FORGET * 1000
        with self._plock:
            if t.private:
                p = self.peers.get(t.node.hex())
                return [C.Recipient(p.node_id, p.prekey_id, p.prekey_public)] if p and p.prekey_public else []
            out = [p for p in self.peers.values()
                   if p.prekey_public and p.announced >= cutoff and p.in_talkgroup(t.talkgroup.tag)]
            out.sort(key=lambda p: not p.online)
            return [C.Recipient(p.node_id, p.prekey_id, p.prekey_public) for p in out]

    def _salt(self, t: Target) -> bytes:
        return self.cfg.mesh.key if t.private else t.talkgroup.key

    # ================================================================= voice: send
    def start_talk(self, t: Target, codec=1, sample_rate=48000, frame_ms=20, name: str | None = None) -> TxStream:
        """name: the talker name receivers show for this transmission (default: this node's name), e.g. a
        radio gateway naming the caller it relays."""
        s = TxStream(self, t)

        def f():
            if self.tx is not None and not self.tx.ended:
                self._send_voice(self.tx, b"", True)
                self.tx.ended = True
            self.tx = s
            rc = self._recipients(t)
            s.recipients = len(rc)
            meta = C.str8(name or self.cfg.name) + struct.pack(">BHB", codec, sample_rate, frame_ms)
            flags = C.FLAG_PRIVATE if t.private else C.FLAG_GROUP
            s.key_frames = C.build_envelopes(self.id, C.VOICE_KEY, flags, t.dst, self._salt(t), s.sid, s.key, meta, rc)
            for fr in s.key_frames:
                self._emit(fr)
            for d in (0.4, 1.5):
                def resend():
                    if not s.ended:
                        for fr in s.key_frames:
                            self._emit(C.Frame(fr.type, fr.flags, fr.src, fr.dst, fr.body))
                self._schedule(d, resend)
            if t.private:
                self._private_activity(t.node)
        self._post(f)
        return s

    def _send_voice(self, s: TxStream, payload: bytes, end: bool):
        if s.ended or s.seq >= 0xFFFF:
            return
        seq = s.seq
        s.seq += 1
        aad = s.sid + struct.pack(">HB", seq, 1 if end else 0)
        ct = C.seal(s.key, C.voice_nonce(s.sid, seq), aad, payload)
        flags = C.FLAG_PRIVATE if s.target.private else C.FLAG_GROUP
        self._emit(C.Frame(C.VOICE, flags, self.id.node_id, s.target.dst, aad + ct))
        if s.target.private and seq % 50 == 0:
            self._private_activity(s.target.node)
        if end:
            s.ended = True

    # ================================================================= voice: receive
    def _group_for(self, f):
        return self.cfg.talkgroup_by_tag(f.dst) if f.is_group else None

    def _addressed_to_us(self, f) -> bool:
        if f.is_group:
            return self._group_for(f) is not None
        return f.dst == self.id.node_id

    def _on_voice_key(self, f):
        if not self._addressed_to_us(f) or len(f.body) < 8:
            return
        sid = f.body[:8]
        if sid.hex() in self.rx:
            return
        tg = self._group_for(f)
        o = C.open_envelope(self.id, f, tg.key if tg else self.cfg.mesh.key)
        if o is None:
            self._reannounce_soon()
            return
        r = C.Reader(o.payload)
        name = r.str8()
        codec, rate, ms = r.u8(), r.u16(), r.u8()
        s = RxStream(sid.hex(), sid, f.src, name, tg, o.content_key, codec, rate, ms)
        self.rx[s.id] = s
        self._log(f"rx start {name}" + (f" on {tg.name}" if tg else " (private)"))
        self.l.on_rx_start(s)
        if tg is None:
            self._private_activity(f.src)
        for e in self.early.pop(s.id, ([], 0))[0]:
            self._deliver_voice(s, e)

    def _on_voice(self, f):
        if not self._addressed_to_us(f) or len(f.body) < 11:
            return
        sid = f.body[:8].hex()
        s = self.rx.get(sid)
        if s is None:
            lst, at = self.early.setdefault(sid, ([], time.time()))
            if len(lst) < 100:
                lst.append(f)
            return
        self._deliver_voice(s, f)

    def _deliver_voice(self, s: RxStream, f):
        if s.ended:
            return
        try:
            seq, flags = struct.unpack(">HB", f.body[8:11])
            payload = C.open_(s.key, C.voice_nonce(s.sid, seq), f.body[:11], f.body[11:])
        except (C.MeshError, struct.error):
            return
        if seq in s.seen:
            return
        s.seen.add(seq)
        s.last_rx = time.time()
        if payload:
            self.l.on_rx_audio(s, seq, payload)
        if flags & 1:
            self._end_rx(s)

    def _end_rx(self, s):
        if s.ended:
            return
        s.ended = True
        self._log(f"rx end {s.sender_name}")
        self.l.on_rx_end(s)
        self._schedule(30, lambda: self.rx.pop(s.id, None))

    def _check_rx(self):
        now = time.time()
        for s in list(self.rx.values()):
            if not s.ended and now - s.last_rx > RX_TIMEOUT:
                self._end_rx(s)
        for k in [k for k, (_, at) in self.early.items() if now - at > 3]:
            del self.early[k]
        self._schedule(0.25, self._check_rx)

    # ================================================================= messages
    def send_message(self, t: Target, payload: bytes) -> int:
        rc = self._recipients(t)
        if not rc:
            self._post(self._reannounce_soon)
            return 0
        flags = (C.FLAG_PRIVATE | C.FLAG_STORE) if t.private else C.FLAG_GROUP
        frames = C.build_envelopes(self.id, C.MESSAGE, flags, t.dst, self._salt(t), os.urandom(8),
                                   os.urandom(32), payload, rc)

        def f():
            for fr in frames:
                self._emit(fr)
        self._post(f)
        return len(rc)

    def _on_message(self, f):
        if not self._addressed_to_us(f) or len(f.body) < 8:
            return
        sid = f.body[:8].hex()
        if sid in self.opened_msgs:
            return
        tg = self._group_for(f)
        o = C.open_envelope(self.id, f, tg.key if tg else self.cfg.mesh.key)
        if o is None:
            return
        self.opened_msgs[sid] = time.time()
        p = self.peer(f.src)
        self.l.on_message(Message(f.src, p.display_name if p else f.src[:4].hex(), tg, o.payload, o.timestamp))

    # ================================================================= hole punching
    def _private_activity(self, node: bytes):
        k = node.hex()
        prev = self.private_active.get(k)
        self.private_active[k] = time.time()
        if prev is None or time.time() - prev > 30:
            self._ensure_direct(node)

    def private_call_tick(self):
        def f():
            if not self.udp:
                return
            now = time.time()
            for l in self.udp.all_links():
                act = self.private_active.get(l.node.hex())
                if l.kind == "direct" and act and now - act < PRIVATE_ACTIVE and now - l.last_tx > 12:
                    l.keepalive()
        self._post(f)

    def _ensure_direct(self, node):
        if not self.cfg.direct_private_calls or not self.udp or not self._server_up() or self.server.udp_port <= 0:
            return
        if self.udp.link(node) is not None or not self._on_server(node):
            return
        self._start_punch(node, False)

    def _start_punch(self, node, reply):
        if self.reflexive and time.time() - self.reflexive_at < 60:
            self._send_punch_now(node, reply)
            return
        s = self.server
        if s is None:
            return
        nonce = os.urandom(8)
        self.stun_waiting[nonce.hex()] = (node, reply)
        host, port = urlsplit(s.config.url).hostname, s.udp_port

        def bg():
            try:
                ip = socket.gethostbyname(host)
                for _ in range(3):
                    self.udp.stun((ip, port), nonce)
                    time.sleep(0.3)
            except OSError:
                pass
        threading.Thread(target=bg, daemon=True).start()

        def fallback():
            w = self.stun_waiting.pop(nonce.hex(), None)
            if w:
                self._send_punch_now(w[0], w[1])
        self._schedule(1.5, fallback)

    def _send_punch_now(self, node, reply):
        cands = ([self.reflexive] if self.reflexive else []) + [(ip, self.udp.port) for ip in local_ipv4()]
        body = bytes([1 if reply else 0, min(8, len(cands))])
        for ip, port in cands[:8]:
            body += bytes([4]) + socket.inet_aton(ip) + struct.pack(">H", port)
        nonce = os.urandom(12)
        self._emit(C.Frame(C.PUNCH, 0, self.id.node_id, node,
                           nonce + C.seal(self.cfg.mesh.control_key, nonce, self.id.node_id + node, body)))

    def _on_punch(self, f):
        plain = C.open_(self.cfg.mesh.control_key, f.body[:12], f.src + f.dst, f.body[12:])
        r = C.Reader(plain)
        is_reply = r.u8() == 1
        cands = []
        for _ in range(r.u8()):
            fam = r.u8()
            ip = r.raw(16 if fam == 6 else 4)
            port = r.u16()
            if fam == 4:
                cands.append((socket.inet_ntoa(ip), port))
        if not self.udp or not self.cfg.direct_private_calls:
            return
        if not is_reply:
            self._start_punch(f.src, True)
        node = f.src
        for i in range(15):
            def fire():
                if self.udp and self.udp.link(node) is None:
                    for c in cands:
                        self.udp.hello(c, node, kind="direct")
            self._schedule(i * 0.3, fire)

    # ================================================================= housekeeping
    def _housekeeping(self):
        now = time.time()
        if self.id.rotate_if_needed(now):
            self.l.on_identity_changed()
            if self.is_connected():
                self._announce()
        elif self.is_connected() and now - self.last_announce > REANNOUNCE_INTERVAL:
            self._announce()
        if self.udp:
            self.udp.expire(now, LAN_LINK_TTL, DIRECT_LINK_TTL)
            if now - self.last_beacon >= BEACON_INTERVAL:
                self._discover()
            else:
                self._hello_static()
        for k in [k for k, t in self.private_active.items() if now - t > PRIVATE_ACTIVE]:
            del self.private_active[k]
        for k in [k for k, t in self.opened_msgs.items() if now - t > 48 * 3600]:
            del self.opened_msgs[k]
        with self._plock:
            gone = [k for k, p in self.peers.items() if now - max(p.announced / 1000, p.last_heard) > PEER_FORGET]
            for k in gone:
                del self.peers[k]
        self._refresh_via()
        if gone:
            self.l.on_peers_changed()
        self.l.on_state_changed()
