"""Links: WebSocket session with a coordination server, and UDP links to other phones/PCs."""
from __future__ import annotations

import base64
import hashlib
import ipaddress
import os
import socket
import ssl
import struct
import threading
import time
from urllib.parse import urlsplit

from . import core as C

# ============================================================================ WebSocket client

GUID = b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MAX_MESSAGE = 256 * 1024


class _PinnedCert(Exception):
    pass


class WsClient:
    """Minimal RFC 6455 client; answers the server's pings from the reader thread."""

    def __init__(self, sock):
        self.sock = sock
        self._wlock = threading.Lock()
        self.closed = False
        self._buf = b""

    @classmethod
    def connect(cls, url: str, pin_sha256: str = "", timeout: float = 15.0) -> "WsClient":
        u = urlsplit(url)
        tls = u.scheme in ("wss", "https")
        host = u.hostname
        port = u.port or (443 if tls else 80)
        raw = socket.create_connection((host, port), timeout=timeout)
        raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        s = raw
        if tls:
            pin = (pin_sha256 or "").replace(":", "").strip().lower()
            if pin:
                ctx = ssl.create_default_context()
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE  # checked against the pin right below
                s = ctx.wrap_socket(raw, server_hostname=host)
                der = s.getpeercert(binary_form=True)
                if hashlib.sha256(der).hexdigest() != pin:
                    s.close()
                    raise ssl.SSLError("server certificate does not match the pinned SHA-256")
            else:
                s = ssl.create_default_context().wrap_socket(raw, server_hostname=host)
        c = cls(s)
        try:
            c._handshake(u, host, port, tls)
        except Exception:
            c.close()
            raise
        s.settimeout(None)
        return c

    def _handshake(self, u, host, port, tls):
        key = base64.b64encode(os.urandom(16)).decode()
        path = (u.path or "/") + (("?" + u.query) if u.query else "")
        hostport = host if port == (443 if tls else 80) else f"{host}:{port}"
        req = (f"GET {path} HTTP/1.1\r\nHost: {hostport}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
               f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\nUser-Agent: mesh-ptt-desktop\r\n\r\n")
        self.sock.sendall(req.encode())
        head = b""
        while b"\r\n\r\n" not in head:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("closed during handshake")
            head += chunk
            if len(head) > 16384:
                raise ConnectionError("header too long")
        head, self._buf = head.split(b"\r\n\r\n", 1)
        lines = head.decode("latin-1").split("\r\n")
        if not lines[0].startswith("HTTP/1.1 101"):
            raise ConnectionError(f"WebSocket upgrade refused: {lines[0]}")
        expect = base64.b64encode(hashlib.sha1(key.encode() + GUID).digest()).decode()
        ok = any(l.split(":", 1)[0].strip().lower() == "sec-websocket-accept" and l.split(":", 1)[1].strip() == expect
                 for l in lines[1:] if ":" in l)
        if not ok:
            raise ConnectionError("bad WebSocket accept")

    def _read_exact(self, n: int) -> bytes:
        while len(self._buf) < n:
            chunk = self.sock.recv(max(65536, n - len(self._buf)))
            if not chunk:
                raise ConnectionError("closed")
            self._buf += chunk
        out, self._buf = self._buf[:n], self._buf[n:]
        return out

    def read(self) -> bytes:
        msg = b""
        while True:
            b0, b1 = self._read_exact(2)
            fin, op = b0 & 0x80, b0 & 0x0F
            n = b1 & 0x7F
            if n == 126:
                n = struct.unpack(">H", self._read_exact(2))[0]
            elif n == 127:
                n = struct.unpack(">Q", self._read_exact(8))[0]
            if n > MAX_MESSAGE:
                raise ConnectionError("message too large")
            mask = self._read_exact(4) if b1 & 0x80 else None
            payload = self._read_exact(n)
            if mask:
                payload = bytes(c ^ mask[i & 3] for i, c in enumerate(payload))
            if op == 0x9:
                self._send(0xA, payload)
            elif op == 0xA:
                continue
            elif op == 0x8:
                raise ConnectionError("closed by server")
            elif op in (0, 1, 2):
                msg += payload
                if fin:
                    return msg
            else:
                raise ConnectionError(f"bad opcode {op}")

    def send(self, data: bytes):
        self._send(0x2, data)

    def _send(self, op: int, data: bytes):
        n = len(data)
        if n < 126:
            hdr = bytes([0x80 | op, 0x80 | n])
        elif n <= 0xFFFF:
            hdr = bytes([0x80 | op, 0x80 | 126]) + struct.pack(">H", n)
        else:
            hdr = bytes([0x80 | op, 0x80 | 127]) + struct.pack(">Q", n)
        mask = os.urandom(4)
        # XOR with numpy-free speed: repeat the mask and xor as big ints
        m = (mask * (n // 4 + 1))[:n]
        masked = (int.from_bytes(data, "big") ^ int.from_bytes(m, "big")).to_bytes(n, "big") if n else b""
        with self._wlock:
            if self.closed:
                raise ConnectionError("closed")
            self.sock.sendall(hdr + mask + masked)

    def close(self):
        if self.closed:
            return
        try:
            self._send(0x8, b"\x03\xe8")
        except Exception:
            pass
        self.closed = True
        try:
            self.sock.close()
        except OSError:
            pass


# ============================================================================ servers

DEFAULT_PORT = 8443  # used when an https address gives no port


def normalize_url(u: str) -> str:
    s = (u or "").strip().rstrip("/")
    if s and "://" not in s:
        s = "https://" + s
    if s.lower().startswith("https://"):
        try:
            u = urlsplit(s)
            if u.hostname and u.port is None:
                s = "https://" + u.netloc + ":" + str(DEFAULT_PORT) + s[8 + len(u.netloc):]
        except ValueError:
            pass
    return s


class ServerConfig:
    def __init__(self, url: str, name: str = "", token: str = "", pin: str = "", learned: bool = False):
        self.url = normalize_url(url)
        self.name = (name or "").strip() or (urlsplit(self.url).hostname or self.url)
        self.token = (token or "").strip()
        self.pin = (pin or "").strip()
        self.learned = learned

    def ws_url(self) -> str:
        if self.url.lower().startswith("http://"):
            return "ws://" + self.url[7:] + "/v1/ws"
        return "wss://" + self.url.split("://", 1)[1] + "/v1/ws"

    def __eq__(self, o):
        return isinstance(o, ServerConfig) and o.url.lower() == self.url.lower()

    def __hash__(self):
        return hash(self.url.lower())


def ping(s: ServerConfig, timeout: float = 3.0) -> float:
    """Seconds for GET /v1/ping, or inf."""
    import http.client

    u = urlsplit(s.url)
    start = time.monotonic()
    try:
        if u.scheme == "http":
            c = http.client.HTTPConnection(u.hostname, u.port or 80, timeout=timeout)
        else:
            ctx = ssl.create_default_context()
            if s.pin:
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE
            c = http.client.HTTPSConnection(u.hostname, u.port or 443, timeout=timeout, context=ctx)
        c.request("GET", "/v1/ping")
        r = c.getresponse()
        r.read()
        c.close()
        return time.monotonic() - start if r.status == 200 else float("inf")
    except Exception:
        return float("inf")


C_HELLO, C_SUBSCRIBE, C_FRAME = 0x01, 0x02, 0x03
S_CHALLENGE, S_WELCOME, S_PRESENCE, S_JOINED, S_LEFT, S_FRAME, S_ERROR, S_SERVERS, S_WHERE = range(0x81, 0x8A)


class ServerLink:
    kind = "server"
    peer = None

    def __init__(self, config: ServerConfig, ident: C.Identity, mesh: C.MeshKeys, cb):
        self.config = config
        self.ident, self.mesh, self.cb = ident, mesh, cb
        self.ws = None
        self.up = False
        self.stopped = False
        self.server_id = ""
        self.udp_port = 0

    def start(self):
        threading.Thread(target=self._run, name="mesh-server", daemon=True).start()

    def _run(self):
        reason, fatal = "closed", False
        try:
            self.ws = WsClient.connect(self.config.ws_url(), self.config.pin, 15)
            ch = self.ws.read()
            if len(ch) < 33 or ch[0] != S_CHALLENGE:
                raise ConnectionError("no challenge")
            sig = self.ident.sign(b"PTTSRV1" + ch[1:33] + self.mesh.network_id + self.ident.node_id)
            tok = self.config.token.encode()[:255]
            self.ws.send(bytes([C_HELLO, 1]) + self.mesh.network_id + self.ident.ed_public + sig
                         + bytes([len(tok)]) + tok)
            while not self.stopped:
                m = self.ws.read()
                if m:
                    self._handle(m)
        except _Refused as e:
            reason, fatal = str(e), True
        except Exception as e:
            reason = str(e) or type(e).__name__
        finally:
            was_up = self.up
            self.up = False
            if self.ws:
                self.ws.close()
            if not self.stopped or was_up:
                self.cb.on_server_down(self, reason, fatal)

    def _handle(self, m: bytes):
        r = C.Reader(m[1:])
        op = m[0]
        if op == S_WELCOME:
            self.server_id = r.str8()
            r.u16()
            self.udp_port = r.u16()
            self.up = True
            self.cb.on_server_up(self)
        elif op == S_ERROR:
            code = r.u8()
            raise _Refused(f"{r.rest().decode('utf-8', 'replace')} ({code})")
        elif op == S_PRESENCE:
            self.cb.on_presence(self, [r.raw(16) for _ in range(r.u16())], True, True)
        elif op in (S_JOINED, S_LEFT):
            self.cb.on_presence(self, [r.raw(16)], False, op == S_JOINED)
        elif op == S_FRAME:
            self.cb.on_server_frame(self, r.rest())
        elif op == S_SERVERS:
            self.cb.on_servers(self, [r.str8() for _ in range(r.u8())])
        elif op == S_WHERE:
            where = {}
            for _ in range(r.u16()):
                node = r.raw(16).hex()
                where[node] = r.str8()
            on_where = getattr(self.cb, "on_where", None)
            if on_where:
                on_where(self, where)

    def subscribe(self, tags):
        tags = list(tags)[:255]
        self._send(bytes([C_SUBSCRIBE, len(tags)]) + b"".join(tags))

    def _send(self, b: bytes) -> bool:
        ws = self.ws
        if ws is None or not self.up:
            return False
        try:
            ws.send(b)
            return True
        except Exception:
            ws.close()
            return False

    def send(self, frame: bytes) -> bool:
        return self._send(bytes([C_FRAME]) + frame)

    def stop(self):
        self.stopped = True
        if self.ws:
            self.ws.close()

    def is_up(self) -> bool:
        return self.up

    def describe(self) -> str:
        return self.config.name


class _Refused(Exception):
    pass


# ============================================================================ UDP

BEACON, HELLO, DATA, STUN_REQ, STUN_RESP = 0xA0, 0xA1, 0xA2, 0xB0, 0xB1


class UdpLink:
    def __init__(self, t, node, ed_public, addr, kind, my_eph, their_eph, send_key, recv_key):
        self.t, self.node, self.ed_public, self.addr, self.kind = t, node, ed_public, addr, kind
        self.peer = node
        self.my_eph, self.their_eph, self.send_key, self.recv_key = my_eph, their_eph, send_key, recv_key
        self.send_counter = 0
        self.max_recv = 0
        self.window: set = set()
        self.last_rx = time.time()
        self.last_data_rx = 0.0  # last authenticated data packet: both sides hold the same keys
        self.last_tx = 0.0
        self.up = True
        self._lock = threading.Lock()

    def accept_counter(self, c: int) -> bool:
        with self._lock:
            if c <= 0:
                return False
            if c > self.max_recv:
                return True
            return self.max_recv - c < 1024 and c not in self.window

    def commit_counter(self, c: int):
        with self._lock:
            self.max_recv = max(self.max_recv, c)
            self.window.add(c)
            if len(self.window) > 2048:
                lo = self.max_recv - 1024
                self.window = {x for x in self.window if x > lo}

    def send(self, frame: bytes) -> bool:
        if not self.up:
            return False
        self.last_tx = time.time()
        return self.t.send_data(self, frame)

    def keepalive(self):
        self.send(b"")

    def is_up(self) -> bool:
        return self.up

    def describe(self) -> str:
        return f"{self.kind} {self.addr[0]}:{self.addr[1]}"


def _site_local(ip: str) -> bool:
    try:
        a = ipaddress.ip_address(ip)
        return a.is_private or a.is_link_local or a.is_loopback
    except ValueError:
        return False


def local_ipv4() -> list:
    out = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254."):
                out.add(ip)
    except OSError:
        pass
    try:  # the address used for the default route
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.0.2.1", 9))
        out.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    return sorted(out)


def broadcast_addresses() -> list:
    out = ["255.255.255.255"]
    for ip in local_ipv4():  # assume /24 when the mask isn't known (stdlib has no netmask API)
        out.append(".".join(ip.split(".")[:3]) + ".255")
    return list(dict.fromkeys(out))


class UdpTransport:
    def __init__(self, ident: C.Identity, mesh: C.MeshKeys, cb):
        self.ident, self.mesh, self.cb = ident, mesh, cb
        self.sock = None
        self.running = False
        self.links: dict = {}       # hex node -> UdpLink
        self.by_prefix: dict = {}   # hex 8 -> UdpLink
        self.pending: dict = {}     # key -> (eph priv, created)
        self.addr_kind: dict = {}
        self._plock = threading.Lock()

    def start(self, port: int):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        try:
            s.bind(("0.0.0.0", port))
        except OSError:
            s.bind(("0.0.0.0", 0))
        self.sock = s
        self.running = True
        threading.Thread(target=self._loop, name="mesh-udp", daemon=True).start()

    @property
    def port(self) -> int:
        return self.sock.getsockname()[1] if self.sock else 0

    def stop(self):
        self.running = False
        if self.sock:
            self.sock.close()
        for l in self.links.values():
            l.up = False
        self.links.clear()
        self.by_prefix.clear()

    def _sendto(self, b: bytes, addr) -> bool:
        try:
            self.sock.sendto(b, addr)
            return True
        except (OSError, AttributeError):
            return False

    def _loop(self):
        while self.running:
            try:
                data, addr = self.sock.recvfrom(65536)
            except OSError:
                if not self.running:
                    return
                continue
            if not data:
                continue
            try:
                t = data[0]
                if t == BEACON:
                    self._on_beacon(data, addr)
                elif t == HELLO:
                    self._on_hello(data, addr)
                elif t == DATA:
                    self._on_data(data, addr)
                elif t == STUN_RESP:
                    self._on_stun(data)
            except (C.MeshError, ValueError, IndexError, struct.error):
                pass
            except Exception as e:  # pragma: no cover
                print("[mesh-udp]", repr(e))

    # ------------------------------------------------------------- beacons
    def beacon(self, default_port: int):
        plain = self.ident.node_id + struct.pack(">QH", int(time.time() * 1000), self.port)
        nonce = os.urandom(12)
        pkt = bytes([BEACON]) + nonce + C.seal(self.mesh.link_key, nonce, bytes([BEACON]), plain)
        for b in broadcast_addresses():
            for p in dict.fromkeys((self.port, default_port)):
                self._sendto(pkt, (b, p))

    def _on_beacon(self, d, addr):
        plain = C.open_(self.mesh.link_key, d[1:13], bytes([BEACON]), d[13:])
        r = C.Reader(plain)
        node = r.raw(16)
        r.u64()
        port = r.u16()
        if node == self.ident.node_id:
            return
        a = (addr[0], port)
        l = self.links.get(node.hex())
        if l is not None and l.up:
            l.last_rx = time.time()
            return
        self.addr_kind[a] = "lan"
        self.hello(a, node)

    # ------------------------------------------------------------- handshake
    def hello(self, to, expect_node: bytes | None = None, kind: str | None = None):
        if kind:
            self.addr_kind[(to[0], to[1])] = kind
        if expect_node is not None:
            l = self.links.get(expect_node.hex())
            if l is not None and l.up:  # linked meanwhile: keep its key so the other side doesn't rekey
                self._send_hello(to, l.my_eph, False)
                return
        key = expect_node.hex() if expect_node else f"addr:{to[0]}:{to[1]}"
        with self._plock:
            if key not in self.pending:
                self.pending[key] = (C.x25519_private(), time.time())
            eph = self.pending[key][0]
        self._send_hello(to, eph, False)

    def _send_hello(self, to, eph_priv, reply):
        eph_pub = C.x25519_public(eph_priv)
        ts = int(time.time() * 1000)
        sig = self.ident.sign(b"PTTLNK1" + self.ident.node_id + eph_pub + struct.pack(">Q", ts))
        plain = (self.ident.node_id + self.ident.ed_public + eph_pub + struct.pack(">Q", ts)
                 + bytes([1 if reply else 0]) + sig)
        nonce = os.urandom(12)
        self._sendto(bytes([HELLO]) + nonce + C.seal(self.mesh.link_key, nonce, bytes([HELLO]), plain), to)

    def _on_hello(self, d, addr):
        plain = C.open_(self.mesh.link_key, d[1:13], bytes([HELLO]), d[13:])
        r = C.Reader(plain)
        node, edp, their, ts = r.raw(16), r.raw(32), r.raw(32), r.u64()
        is_reply = r.u8() == 1
        sig = r.raw(64)
        if node == self.ident.node_id:
            return
        if C.node_id_of(edp) != node:
            raise C.MeshError("hello id mismatch")
        if abs(time.time() * 1000 - ts) > 600_000:
            raise C.MeshError("stale hello")
        if not C.ed25519_verify(edp, b"PTTLNK1" + node + their + struct.pack(">Q", ts), sig):
            raise C.MeshError("bad hello signature")
        hx = node.hex()
        ex = self.links.get(hx)
        if ex is not None and ex.up and ex.their_eph == their:
            ex.addr = addr
            ex.last_rx = time.time()
            if not is_reply:
                self._send_hello(addr, ex.my_eph, True)
            return
        with self._plock:
            mine = self.pending.pop(hx, None)
            by_addr = self.pending.pop(f"addr:{addr[0]}:{addr[1]}", None)
            my_eph = (mine or by_addr or (C.x25519_private(), 0))[0]
        shared = C.x25519(my_eph, their)
        me_low = self.ident.node_id < node
        low, high = (self.ident.node_id, node) if me_low else (node, self.ident.node_id)
        okm = C.hkdf(self.mesh.link_key, shared, b"ptt link keys v1" + low + high, 64)
        kind = self.addr_kind.get((addr[0], addr[1])) or ("lan" if _site_local(addr[0]) else "direct")
        send_key, recv_key = (okm[:32], okm[32:]) if me_low else (okm[32:], okm[:32])
        l = UdpLink(self, node, edp, addr, kind, my_eph, their, send_key, recv_key)
        old = self.links.get(hx)
        self.links[hx] = l
        self.by_prefix[node[:8].hex()] = l
        if old is not None:
            old.up = False
        if not is_reply:
            self._send_hello(addr, my_eph, True)
        self.cb.on_link_up(l, old is None or not old.up)

    # ------------------------------------------------------------- data
    def send_data(self, l: UdpLink, frame: bytes) -> bool:
        with l._lock:
            l.send_counter += 1
            ctr = l.send_counter
        hdr = bytes([DATA]) + self.ident.node_id[:8] + struct.pack(">Q", ctr)
        nonce = bytes(4) + struct.pack(">Q", ctr)
        return self._sendto(hdr + C.seal(l.send_key, nonce, hdr, frame), l.addr)

    def _on_data(self, d, addr):
        if len(d) < 17 + 16:
            return
        l = self.by_prefix.get(d[1:9].hex())
        if l is None or not l.up:
            return
        ctr = struct.unpack(">Q", d[9:17])[0]
        if not l.accept_counter(ctr):
            return
        frame = C.open_(l.recv_key, bytes(4) + d[9:17], d[:17], d[17:])
        l.commit_counter(ctr)
        l.last_rx = l.last_data_rx = time.time()
        if tuple(addr) != tuple(l.addr):
            l.addr = addr
        if frame:
            self.cb.on_udp_frame(l, frame)

    # ------------------------------------------------------------- STUN
    def stun(self, server_addr, nonce: bytes):
        self._sendto(bytes([STUN_REQ]) + nonce, server_addr)

    def _on_stun(self, d):
        r = C.Reader(d[1:])
        nonce = r.raw(8)
        fam = r.u8()
        ip = r.raw(16 if fam == 6 else 4)
        port = r.u16()
        self.cb.on_stun_reply(nonce, (str(ipaddress.ip_address(ip)), port))

    # ------------------------------------------------------------- housekeeping
    def link(self, node: bytes):
        l = self.links.get(node.hex())
        return l if l is not None and l.up else None

    def all_links(self) -> list:
        return [l for l in list(self.links.values()) if l.up]

    def expire(self, now: float, lan_ttl: float, direct_ttl: float):
        for l in list(self.links.values()):
            ttl = direct_ttl if l.kind == "direct" else lan_ttl
            if now - l.last_rx > ttl:
                self.links.pop(l.node.hex(), None)
                self.by_prefix.pop(l.node[:8].hex(), None)
                if l.up:
                    l.up = False
                    self.cb.on_link_down(l)
        with self._plock:
            for k in [k for k, v in self.pending.items() if now - v[1] > 30]:
                del self.pending[k]


def federation_line(body: bytes) -> str:
    """Describes the federation counts in a /v1/ping reply."""
    import json
    try:
        d = json.loads(body.decode("utf-8", "replace"))
    except ValueError:
        d = {}
    if "federated" not in d:
        return "• Federation: off on this server (no FED_SECRET)"
    linked = int(d.get("federated") or 0)
    known = int(d.get("federation_known", linked) or 0)
    if known == 0:
        return "• Federation: on, but no other servers configured or connected yet"
    if linked < known:
        mark = "✗" if linked == 0 else "•"
        return (f"{mark} Federation: linked with {linked} of {known} known servers; the server's log and "
                "/v1/stats say why the rest can't be reached")
    return f"✓ Federation: linked with {linked} other server" + ("" if linked == 1 else "s")


def diagnose(s: ServerConfig) -> str:
    """Step-by-step check for the "Test" button: DNS, TCP, HTTPS /v1/ping, WebSocket handshake."""
    import http.client

    u = urlsplit(s.url)
    tls = u.scheme != "http"
    host, port = u.hostname, u.port or (443 if tls else 80)
    out = [s.url, ""]
    try:
        addrs = sorted({i[4][0] for i in socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)})
        out.append(f"✓ DNS: {host} → {', '.join(addrs)}")
    except OSError as e:
        out.append(f"✗ DNS: can't resolve {host} ({e})")
        return "\n".join(out)
    try:
        socket.create_connection((host, port), timeout=5).close()
        out.append(f"✓ TCP: port {port} open")
    except OSError as e:
        out.append(f"✗ TCP: can't connect to {host}:{port} ({e})\nIs the server running, and the port open / forwarded?")
        return "\n".join(out)
    try:
        if tls:
            ctx = ssl.create_default_context()
            if s.pin:
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE
            c = http.client.HTTPSConnection(host, port, timeout=5, context=ctx)
        else:
            c = http.client.HTTPConnection(host, port, timeout=5)
        c.request("GET", "/v1/ping")
        r = c.getresponse()
        body = r.read()
        c.close()
        if r.status == 200:
            out.append("✓ HTTPS: certificate trusted, /v1/ping OK" if tls else "✓ HTTP: /v1/ping OK")
            out.append(federation_line(body))
        else:
            out.append(f"✗ HTTP {r.status} from /v1/ping: not a PTT coordination server (wrong port, or a reverse proxy "
                       "that doesn't forward to it?)")
    except ssl.SSLError as e:
        out.append(f"✗ TLS: {e}\nThe certificate isn't trusted or doesn't match {host}. Use a CA-signed certificate "
                   "(Let's Encrypt), or enter its SHA-256 in the server's certificate field.")
        return "\n".join(out)
    except OSError as e:
        out.append(f"✗ HTTP: {e}")
        return "\n".join(out)
    try:
        w = WsClient.connect(s.ws_url(), s.pin, 8)
        try:
            m = w.read()
            if m and m[0] == S_CHALLENGE:
                r2 = C.Reader(m[33:])
                ping_s = r2.u16()
                out.append(f"✓ WebSocket: connected to \"{r2.str8()}\" (keepalive every {ping_s} s)")
            else:
                out.append("✗ WebSocket: unexpected reply")
        finally:
            w.close()
    except Exception as e:
        out.append(f"✗ WebSocket: {e}\nIf a reverse proxy is in front, it must pass WebSocket upgrades on /v1/ws.")
        return "\n".join(out)
    if s.token:
        out.append("(An access token is set; it's checked when the radio connects.)")
    out.append("\nThe server is reachable.")
    return "\n".join(out)
