"""Mesh PTT protocol primitives: keys, identity, frames, announces and sealed envelopes.

A port of the app's Java mesh core (mesh/src/main/java/me/radiomesh/mesh); the wire format is
described in PROTOCOL.md and is identical, so Windows and Android interoperate.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import os
import re
import struct
import threading
import time
from dataclasses import dataclass, field

from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives import serialization

PBKDF2_ITERATIONS = 100_000
ROTATE_S = 3600


class MeshError(Exception):
    """A frame or key that couldn't be parsed, authenticated or decrypted."""


# ---------------------------------------------------------------------------- symmetric

def hkdf(salt: bytes | None, ikm: bytes, info: bytes | str, length: int) -> bytes:
    if isinstance(info, str):
        info = info.encode()
    prk = hmac.new(salt if salt else bytes(32), ikm, hashlib.sha256).digest()
    out, t, i = b"", b"", 1
    while len(out) < length:
        t = hmac.new(prk, t + info + bytes([i]), hashlib.sha256).digest()
        out += t
        i += 1
    return out[:length]


def seal(key: bytes, nonce: bytes, aad: bytes | None, plaintext: bytes) -> bytes:
    return AESGCM(key).encrypt(nonce, plaintext, aad or None)


def open_(key: bytes, nonce: bytes, aad: bytes | None, ciphertext: bytes) -> bytes:
    if len(ciphertext) < 16:
        raise MeshError("ciphertext too short")
    try:
        return AESGCM(key).decrypt(nonce, ciphertext, aad or None)
    except InvalidTag:
        raise MeshError("decryption failed") from None


def sha256(*parts: bytes) -> bytes:
    h = hashlib.sha256()
    for p in parts:
        h.update(p)
    return h.digest()


# ---------------------------------------------------------------------------- curves (raw keys)

def x25519_private() -> bytes:
    return X25519PrivateKey.generate().private_bytes_raw()


def x25519_public(priv: bytes) -> bytes:
    return X25519PrivateKey.from_private_bytes(priv).public_key().public_bytes_raw()


def x25519(priv: bytes, pub: bytes) -> bytes:
    try:
        s = X25519PrivateKey.from_private_bytes(priv).exchange(X25519PublicKey.from_public_bytes(pub))
    except ValueError as e:
        raise MeshError("bad public key") from e
    if not any(s):
        raise MeshError("bad public key")
    return s


def ed25519_public(priv: bytes) -> bytes:
    return Ed25519PrivateKey.from_private_bytes(priv).public_key().public_bytes_raw()


def ed25519_sign(priv: bytes, msg: bytes) -> bytes:
    return Ed25519PrivateKey.from_private_bytes(priv).sign(msg)


def ed25519_verify(pub: bytes, msg: bytes, sig: bytes) -> bool:
    try:
        Ed25519PublicKey.from_public_bytes(pub).verify(sig, msg)
        return True
    except (InvalidSignature, ValueError):
        return False


# ---------------------------------------------------------------------------- keys

_KEY_CACHE: dict = {}
_KEY_LOCK = threading.Lock()


def parse_key(text: str, purpose: str) -> bytes:
    """64 hex digits, base64 of 32 bytes, or a passphrase (PBKDF2)."""
    s = (text or "").strip()
    if not s:
        raise ValueError("empty key")
    if re.fullmatch(r"(?i)[0-9a-f]{64}", s):
        return bytes.fromhex(s)
    b64 = s[7:] if s.startswith("base64:") else s
    if re.fullmatch(r"[A-Za-z0-9+/_-]{43}=?", b64):
        try:
            raw = base64.urlsafe_b64decode(b64 + "=" * (-len(b64) % 4)) if ("-" in b64 or "_" in b64) \
                else base64.b64decode(b64 + "=" * (-len(b64) % 4))
            if len(raw) == 32:
                return raw
        except ValueError:
            pass
    with _KEY_LOCK:
        k = (purpose, s)
        if k not in _KEY_CACHE:
            _KEY_CACHE[k] = hashlib.pbkdf2_hmac("sha256", s.encode(), f"radiomesh-ptt/{purpose}".encode(),
                                                PBKDF2_ITERATIONS, 32)
        return _KEY_CACHE[k]


def generate_key() -> str:
    return base64.b64encode(os.urandom(32)).decode()


class MeshKeys:
    def __init__(self, key: bytes):
        if len(key) != 32:
            raise ValueError("mesh key must be 32 bytes")
        self.key = key
        self.network_id = hkdf(None, key, "ptt network id v1", 16)
        self.announce_key = hkdf(None, key, "ptt announce v1", 32)
        self.link_key = hkdf(None, key, "ptt link v1", 32)
        self.control_key = hkdf(None, key, "ptt control v1", 32)

    @classmethod
    def from_text(cls, text: str) -> "MeshKeys":
        return cls(parse_key(text, "mesh"))


class Talkgroup:
    def __init__(self, name: str, key: bytes):
        if len(key) != 32:
            raise ValueError("talkgroup key must be 32 bytes")
        self.name = name
        self.key = key
        self.tag = hkdf(None, key, "ptt talkgroup tag v1", 16)

    @classmethod
    def from_text(cls, name: str, key_text: str) -> "Talkgroup":
        return cls(name, parse_key(key_text, "talkgroup"))

    @property
    def tag_hex(self) -> str:
        return self.tag.hex()


# ---------------------------------------------------------------------------- identity

def node_id_of(ed_public: bytes) -> bytes:
    return sha256(ed_public)[:16]


class Identity:
    """Ed25519 identity + hourly X25519 prekeys (erased after the retention period)."""

    def __init__(self, ed_private: bytes, prekeys: dict | None = None):
        self.ed_private = ed_private
        self.ed_public = ed25519_public(ed_private)
        self.node_id = node_id_of(self.ed_public)
        self._prekeys: dict = dict(prekeys or {})
        self._lock = threading.Lock()
        self.retention_s = 24 * ROTATE_S
        self.rotate_if_needed(time.time())

    @classmethod
    def create(cls) -> "Identity":
        return cls(Ed25519PrivateKey.generate().private_bytes(
            serialization.Encoding.Raw, serialization.PrivateFormat.Raw, serialization.NoEncryption()))

    def rotate_if_needed(self, now: float) -> bool:
        with self._lock:
            cur = int(now // ROTATE_S)
            changed = False
            if cur not in self._prekeys:
                self._prekeys[cur] = x25519_private()
                changed = True
            oldest = int((now - self.retention_s) // ROTATE_S)
            for k in sorted(self._prekeys):
                if k < oldest:
                    del self._prekeys[k]
                    changed = True
            return changed

    def current_prekey(self) -> tuple[int, bytes]:
        with self._lock:
            k = max(self._prekeys)
            return k, x25519_public(self._prekeys[k])

    def prekey_private(self, pid: int) -> bytes | None:
        with self._lock:
            return self._prekeys.get(pid)

    def sign(self, msg: bytes) -> bytes:
        return ed25519_sign(self.ed_private, msg)

    @property
    def short_id(self) -> str:
        return self.node_id[:4].hex()

    # same layout as the Java Identity.serialize()
    def serialize(self) -> bytes:
        with self._lock:
            out = bytes([1]) + self.ed_private + struct.pack(">H", len(self._prekeys))
            for k in sorted(self._prekeys):
                out += struct.pack(">Q", k) + self._prekeys[k]
            return out

    @classmethod
    def deserialize(cls, data: bytes) -> "Identity":
        if not data or data[0] != 1:
            raise MeshError("unknown identity format")
        priv = data[1:33]
        n = struct.unpack(">H", data[33:35])[0]
        pk, p = {}, 35
        for _ in range(n):
            k = struct.unpack(">Q", data[p:p + 8])[0]
            pk[k] = data[p + 8:p + 40]
            p += 40
        return cls(priv, pk)


# ---------------------------------------------------------------------------- frames

ANNOUNCE, VOICE_KEY, VOICE, MESSAGE, PUNCH = 0x01, 0x10, 0x11, 0x20, 0x30
FLAG_GROUP, FLAG_PRIVATE, FLAG_STORE = 0x01, 0x02, 0x04
MAX_HOPS = 8
HEADER = 44
BROADCAST = bytes(16)


@dataclass
class Frame:
    type: int
    flags: int
    src: bytes
    dst: bytes
    body: bytes
    packet_id: bytes = field(default_factory=lambda: os.urandom(8))
    hops: int = 0

    @property
    def is_group(self) -> bool:
        return bool(self.flags & FLAG_GROUP)

    @property
    def is_broadcast(self) -> bool:
        return not any(self.dst)

    @property
    def is_unicast(self) -> bool:
        return not self.is_group and not self.is_broadcast

    def encode(self) -> bytes:
        return bytes([1, self.type, self.hops, self.flags]) + self.packet_id + self.src + self.dst + self.body

    @classmethod
    def decode(cls, b: bytes) -> "Frame":
        if len(b) < HEADER or b[0] != 1:
            raise MeshError("bad frame")
        return cls(type=b[1], hops=b[2], flags=b[3], packet_id=b[4:12], src=b[12:28], dst=b[28:44], body=b[44:])

    def signed_header(self) -> bytes:
        return bytes([1, self.type, self.flags]) + self.src + self.dst


def str8(s: str) -> bytes:
    """1-byte length + UTF-8, cut to 255 bytes without splitting a character (like the Java core)."""
    b = (s or "").encode("utf-8")
    if len(b) > 255:
        n = 255
        while n > 0 and (b[n] & 0xC0) == 0x80:
            n -= 1
        b = b[:n]
    return bytes([len(b)]) + b


class Reader:
    def __init__(self, b: bytes):
        self.b, self.p = b, 0

    def raw(self, n: int) -> bytes:
        if n < 0 or self.p + n > len(self.b):
            raise MeshError("truncated")
        r = self.b[self.p:self.p + n]
        self.p += n
        return r

    def u8(self) -> int:
        return self.raw(1)[0]

    def u16(self) -> int:
        return struct.unpack(">H", self.raw(2))[0]

    def u32(self) -> int:
        return struct.unpack(">I", self.raw(4))[0]

    def u64(self) -> int:
        return struct.unpack(">Q", self.raw(8))[0]

    def str8(self) -> str:
        return self.raw(self.u8()).decode("utf-8", "replace")

    def rest(self) -> bytes:
        return self.raw(len(self.b) - self.p)


# ---------------------------------------------------------------------------- announces

FLAG_RELAY = 0x01


@dataclass
class Announce:
    ed_public: bytes
    node_id: bytes
    timestamp: int
    prekey_id: int
    prekey_public: bytes
    flags: int
    name: str
    tags: list


def build_announce(ident: Identity, mesh: MeshKeys, name: str, tags: list, flags: int, now_ms: int) -> Frame:
    pid, ppub = ident.current_prekey()
    tags = tags[:64]
    unsigned = (ident.ed_public + struct.pack(">QI", now_ms, pid) + ppub + bytes([flags]) + str8(name)
                + bytes([len(tags)]) + b"".join(tags))
    sig = ident.sign(b"PTTANN1" + ident.node_id + unsigned)
    nonce = os.urandom(12)
    return Frame(ANNOUNCE, 0, ident.node_id, BROADCAST, nonce + seal(mesh.announce_key, nonce, ident.node_id,
                                                                     unsigned + sig))


def parse_announce(f: Frame, mesh: MeshKeys) -> Announce:
    if len(f.body) < 28:
        raise MeshError("short announce")
    plain = open_(mesh.announce_key, f.body[:12], f.src, f.body[12:])
    if len(plain) < 64:
        raise MeshError("short announce")
    unsigned, sig = plain[:-64], plain[-64:]
    r = Reader(unsigned)
    edp = r.raw(32)
    nid = node_id_of(edp)
    if nid != f.src:
        raise MeshError("announce node id mismatch")
    if not ed25519_verify(edp, b"PTTANN1" + nid + unsigned, sig):
        raise MeshError("bad announce signature")
    ts, pid = r.u64(), r.u32()
    ppub = r.raw(32)
    flags = r.u8()
    name = r.str8()
    tags = [r.raw(16) for _ in range(r.u8())]
    return Announce(edp, nid, ts, pid, ppub, flags, name, tags)


# ---------------------------------------------------------------------------- envelopes

MAX_PER_CHUNK = 16


@dataclass
class Recipient:
    node_id: bytes
    prekey_id: int
    prekey_public: bytes


@dataclass
class Opened:
    stream_id: bytes
    timestamp: int
    sender_ed_public: bytes
    content_key: bytes
    payload: bytes


def payload_nonce(sid: bytes) -> bytes:
    return sid + b"\xff\xff\x00\x00"


def voice_nonce(sid: bytes, seq: int) -> bytes:
    return sid + struct.pack(">H", seq) + b"\x00\x00"


def _wrap_key(shared: bytes, salt: bytes, sid: bytes, recipient: bytes, dst: bytes) -> bytes:
    return hkdf(salt, shared, b"ptt wrap v1" + sid + recipient + dst, 32)


def build_envelopes(ident: Identity, typ: int, flags: int, dst: bytes, salt: bytes, sid: bytes,
                    content_key: bytes, plaintext: bytes, recipients: list) -> list:
    eph = x25519_private()
    eph_pub = x25519_public(eph)
    payload = seal(content_key, payload_nonce(sid), sid, plaintext)
    ts = int(time.time() * 1000)
    frames = []
    chunks = max(1, (len(recipients) + MAX_PER_CHUNK - 1) // MAX_PER_CHUNK)
    for c in range(chunks):
        part = recipients[c * MAX_PER_CHUNK:(c + 1) * MAX_PER_CHUNK]
        wraps = b""
        n = 0
        for r in part:
            try:
                shared = x25519(eph, r.prekey_public)
            except MeshError:
                continue
            wk = _wrap_key(shared, salt, sid, r.node_id, dst)
            wraps += r.node_id[:8] + struct.pack(">I", r.prekey_id) + seal(wk, bytes(12), eph_pub, content_key)
            n += 1
        unsigned = (sid + struct.pack(">Q", ts) + ident.ed_public + eph_pub + bytes([c, chunks, n]) + wraps
                    + struct.pack(">H", len(payload)) + payload)
        f = Frame(typ, flags, ident.node_id, dst, b"")
        sig = ident.sign(b"PTTSEAL1" + f.signed_header() + unsigned)
        f.body = unsigned + sig
        frames.append(f)
    return frames


def open_envelope(ident: Identity, f: Frame, salt: bytes) -> Opened | None:
    if len(f.body) < 64:
        raise MeshError("short envelope")
    unsigned, sig = f.body[:-64], f.body[-64:]
    r = Reader(unsigned)
    sid, ts, sender = r.raw(8), r.u64(), r.raw(32)
    if node_id_of(sender) != f.src:
        raise MeshError("sender mismatch")
    if not ed25519_verify(sender, b"PTTSEAL1" + f.signed_header() + unsigned, sig):
        raise MeshError("bad envelope signature")
    eph_pub = r.raw(32)
    r.u8()
    r.u8()
    n = r.u8()
    wrapped, pid = None, -1
    for _ in range(n):
        rid, p, w = r.raw(8), r.u32(), r.raw(48)
        if rid == ident.node_id[:8]:
            wrapped, pid = w, p
    payload = r.raw(r.u16())
    if wrapped is None:
        return None
    pk = ident.prekey_private(pid)
    if pk is None:
        raise MeshError(f"prekey {pid} expired or unknown")
    wk = _wrap_key(x25519(pk, eph_pub), salt, sid, ident.node_id, f.dst)
    ck = open_(wk, bytes(12), eph_pub, wrapped)
    return Opened(sid, ts, sender, ck, open_(ck, payload_nonce(sid), sid, payload))
