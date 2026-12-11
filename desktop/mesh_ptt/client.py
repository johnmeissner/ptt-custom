"""The radio: a mesh node (see mesh/) that is always push-to-talk, plus what a PTT screen needs —
talkgroups, peers, who is talking now and who talked last, private calls, alerts and messages.

The UI polls :meth:`RadioClient.snapshot` and drains :attr:`RadioClient.events`; mesh callbacks
arrive on the mesh thread and only touch state under the lock.
"""
from __future__ import annotations

import os
import queue
import struct
import threading
import time
from dataclasses import dataclass, field

from . import alerts as A
from .audio import FRAME, RATE, AudioEngine
from .config import Config
from .mesh import core as MC
from .mesh import (Identity, Listener, MeshConfig, MeshKeys, MeshNode, ServerConfig, Talkgroup as TG, Target)

try:
    import opuslib
except Exception as _e:  # libopus missing (e.g. a CI runner): the mesh still works, audio doesn't
    opuslib = None
    OPUS_ERROR = str(_e)
else:
    OPUS_ERROR = ""

OFFLINE, CONNECTING, ONLINE, RECONNECTING = "offline", "connecting", "online", "reconnecting"
HISTORY_MAX = 100


@dataclass
class Talkgroup:
    id: int
    name: str
    path: str          # tag (hex): the talkgroup's identity
    depth: int = 0
    members: int = 0
    online: int = 0


@dataclass
class Snapshot:
    state: str = OFFLINE
    server: object = None
    via: str = ""
    error: str = ""
    talkgroups: list = field(default_factory=list)
    current: Talkgroup | None = None
    talking_self: bool = False
    talker: str | None = None
    talkers: int = 0
    last_talker: str | None = None
    last_talker_time: float = 0.0
    alert: A.Entry | None = None
    history: list = field(default_factory=list)
    unread: int = 0
    private_name: str | None = None
    server_status: str | None = None
    peers: list = field(default_factory=list)
    node_id: str = ""
    network_id: str = ""


def pack(frames: list) -> bytes:
    """Same packet framing as the Android app: n(1) then n x [len(2) data]."""
    return bytes([len(frames)]) + b"".join(struct.pack(">H", len(f)) + f for f in frames)


def unpack(payload: bytes) -> list:
    out, p = [], 1
    for _ in range(payload[0] if payload else 0):
        if p + 2 > len(payload):
            break
        n = struct.unpack(">H", payload[p:p + 2])[0]
        p += 2
        if p + n > len(payload):
            break
        out.append(payload[p:p + n])
        p += n
    return out


class RadioClient(Listener):
    def __init__(self, config: Config, audio: AudioEngine):
        self.cfg = config
        self.audio = audio
        self.audio.on_mic_frame = self._on_mic_frame
        self.events: queue.Queue = queue.Queue()
        self._lock = threading.RLock()
        self.node: MeshNode | None = None
        self._starting = False
        self._error = ""
        self._talkgroups: list = []
        self._current: str | None = None
        self._private: tuple | None = None       # (node id, name)
        self._private_until = 0.0
        self._talking = False
        self._tx = None
        self._tx_started = 0.0
        self._enc = None
        self._enc_buf: list = []
        self._decoders: dict = {}
        self._rx: dict = {}                      # stream id -> (name, private, tg name)
        self._last_talker = None
        self._last_talker_time = 0.0
        self._history: list = []
        self._seen_ids: dict = {}
        self._unread = 0
        self._alert = None
        self._last_sent = 0.0
        self._last_alarm_sent = 0.0
        self._stop = threading.Event()
        threading.Thread(target=self._tick_loop, name="radio", daemon=True).start()

    # ================================================================= radio on/off
    def connect(self, _server=None):
        """Turns the radio on (the argument is ignored; servers come from the settings)."""
        with self._lock:
            if self.node is not None or self._starting:
                return
            self._starting = True
            self._error = ""
        self.cfg.state["radio_on"] = True
        self.cfg.save_state()
        threading.Thread(target=self._start, name="radio-start", daemon=True).start()

    def _build_config(self) -> MeshConfig | None:
        key = self.cfg.mesh_key()
        if not key:
            return None
        tgs = []
        for t in self.cfg.talkgroups():
            try:
                tgs.append(TG.from_text(t.name, t.secret))
            except ValueError:
                pass
        seen = set()
        tgs = [t for t in tgs if not (t.tag in seen or seen.add(t.tag))]
        servers = [ServerConfig(s.url, s.name, s.token, s.pin) for s in self.cfg.servers()]
        if self.cfg.get("use_learned_servers"):
            token = next((s.token for s in self.cfg.servers() if s.token), "")
            servers += [ServerConfig(u, token=token, learned=True) for u in self.cfg.learned_servers()
                        if ServerConfig(u) not in servers]
        return MeshConfig(MeshKeys.from_text(key), name=self.cfg.username, talkgroups=tgs, servers=servers,
                          static_peers=self.cfg.static_peers(), udp_port=int(self.cfg.get("mesh_udp_port") or 7480),
                          lan_discovery=bool(self.cfg.get("lan_discovery")), relay=bool(self.cfg.get("mesh_relay")),
                          use_learned_servers=bool(self.cfg.get("use_learned_servers")),
                          direct_private_calls=bool(self.cfg.get("direct_private_calls")),
                          prekey_retention_h=int(self.cfg.get("prekey_retention_hours") or 24))

    def _identity(self) -> Identity:
        p = self.cfg.identity_path()
        try:
            with open(p, "rb") as f:
                return Identity.deserialize(f.read())
        except (OSError, MC.MeshError, IndexError, struct.error):
            ident = Identity.create()
            self._save_identity(ident)
            return ident

    def _save_identity(self, ident: Identity):
        p = self.cfg.identity_path()
        try:
            with open(p + ".tmp", "wb") as f:
                f.write(ident.serialize())
            os.replace(p + ".tmp", p)
        except OSError as e:
            print("[radio] can't save identity:", e)

    def _start(self):
        try:
            cfg = self._build_config()
        except Exception as e:
            cfg, err = None, str(e)
        else:
            err = "No mesh key set. Open Talkgroups & keys to set one." if cfg is None else ""
        with self._lock:
            self._starting = False
            if cfg is None:
                self._error = err
                return
            n = MeshNode(self._identity(), cfg, self)
            self.node = n
            self._apply_talkgroups(cfg)
        n.start()

    def _apply_talkgroups(self, cfg: MeshConfig):
        self._talkgroups = list(cfg.talkgroups)
        cur = self.cfg.current_talkgroup()
        if not any(t.tag_hex == cur for t in self._talkgroups):
            cur = None
            for e in self.cfg.talkgroups():
                if e.default:
                    try:
                        cur = TG.from_text(e.name, e.secret).tag_hex
                    except ValueError:
                        pass
                    break
            if cur is None and self._talkgroups:
                cur = self._talkgroups[0].tag_hex
        self._current = cur
        self._update_listening()

    def _update_listening(self):
        n = self.node
        if n is None:
            return
        if self.cfg.get("scan_all_talkgroups"):
            n.set_listening(self._talkgroups)
        else:
            n.set_listening([t for t in self._talkgroups if t.tag_hex == self._current])

    def reload_config(self):
        """Settings, talkgroups or servers changed: apply them (a new mesh key restarts)."""
        def bg():
            try:
                cfg = self._build_config()
            except Exception as e:
                self.events.put(("message", f"Invalid key: {e}"))
                return
            with self._lock:
                n = self.node
                if n is None or cfg is None:
                    return
                if cfg.mesh.key != n.cfg.mesh.key:
                    restart = True
                else:
                    restart = False
                    n.reconfigure(cfg)
                    self._apply_talkgroups(cfg)
            if restart:
                self.disconnect(remember=False)
                self.connect()
        threading.Thread(target=bg, daemon=True).start()

    def disconnect(self, remember=True):
        with self._lock:
            n, self.node = self.node, None
            self._rx.clear()
            self._decoders.clear()
            self._private = None
        if self._talking:
            self._set_talking(False, quiet=True)
        if n is not None:
            n.stop()
        if remember:
            self.cfg.state["radio_on"] = False
            self.cfg.save_state()

    def reconnect_now(self):
        n = self.node
        if n is not None:
            n.network_changed()
        else:
            self.connect()

    def shutdown(self):
        self._stop.set()
        self.disconnect(remember=False)

    # ================================================================= talkgroups, peers, private calls
    def select_talkgroup(self, tg: Talkgroup):
        with self._lock:
            self._current = tg.path
            self._private = None
        self.cfg.set_current_talkgroup(tg.path)
        self._update_listening()

    def _cur_tg(self):
        return next((t for t in self._talkgroups if t.tag_hex == self._current), None)

    def start_private(self, peer):
        with self._lock:
            self._private = (peer.node_id, peer.display_name)
            self._touch_private()

    def end_private(self):
        with self._lock:
            self._private = None

    def _touch_private(self):
        self._private_until = time.time() + max(5, int(self.cfg.get("private_call_hang") or 30))
        n = self.node
        if n is not None:
            n.private_call_tick()

    # ================================================================= PTT
    def ptt_down(self):
        if not self._can_talk():
            self.audio.play("denied")
            return
        if self.cfg.get("togglePtt"):
            self._set_talking(not self._talking)
        elif not self._talking:
            self._set_talking(True)

    def ptt_up(self):
        if not self.cfg.get("togglePtt") and self._talking:
            self._set_talking(False)

    def ptt_toggle(self):
        if self._talking:
            self._set_talking(False)
        elif self._can_talk():
            self._set_talking(True)

    def _can_talk(self) -> bool:
        return self.snapshot_state() == ONLINE and (self._cur_tg() is not None or self._private is not None)

    def _set_talking(self, on: bool, quiet: bool = False):
        if on == self._talking:
            return
        n = self.node
        if on:
            if n is None:
                return
            if self._private is not None:
                target = Target(node=self._private[0])
                self._touch_private()
            else:
                target = Target(talkgroup=self._cur_tg())
            if opuslib is not None and self._enc is None:
                self._enc = opuslib.Encoder(RATE, 1, "voip")
            if self._enc is not None:
                try:
                    self._enc.bitrate = int(self.cfg.get("input_bitrate") or 16000)
                except Exception:
                    pass
            self._enc_buf = []
            self._tx = n.start_talk(target, 1, RATE, 20)
            self._tx_started = time.monotonic()
            self._talking = True
            self.audio.transmitting = True
            tx = self._tx

            def check():
                time.sleep(0.4)
                if self._tx is tx and tx.recipients == 0:
                    self.events.put(("message", "Nobody in this talkgroup is known yet, so nobody can decrypt this."))
            threading.Thread(target=check, daemon=True).start()
        else:
            self._talking = False
            self.audio.transmitting = False
            tx, self._tx = self._tx, None
            if tx is not None:
                if self._enc_buf:
                    tx.send(pack(self._enc_buf))
                    self._enc_buf = []
                tx.end()
            if self._private is not None:
                self._touch_private()
        if not quiet and self.cfg.get("tx_tones"):
            self.audio.play("talk_permit" if on else "tx_end")

    def _on_mic_frame(self, pcm: bytes):
        tx = self._tx
        if tx is None or not self._talking or self._enc is None:
            return
        try:
            self._enc_buf.append(self._enc.encode(pcm, FRAME))
        except Exception as e:
            print("[radio] encode failed:", e)
            return
        fpp = max(1, int(self.cfg.get("audio_per_packet") or 2))
        if len(self._enc_buf) >= fpp:
            tx.send(pack(self._enc_buf))
            self._enc_buf = []

    # ================================================================= mesh callbacks (mesh thread)
    def on_rx_start(self, s):
        hear = s.private or self.cfg.get("scan_all_talkgroups") or (
            s.talkgroup is not None and s.talkgroup.tag_hex == self._current)
        if not hear:
            return
        with self._lock:
            starting = not self._rx
            self._rx[s.id] = (s.sender_name, s.private, s.talkgroup.name if s.talkgroup else None)
            if opuslib is not None:
                self._decoders[s.id] = opuslib.Decoder(RATE, 1)
            if s.private:
                if self._private is None or self._private[0] != s.sender:
                    self._private = (s.sender, s.sender_name)
                self._touch_private()
        if starting and self.cfg.get("rx_tones"):
            self.audio.play("rx_start")

    def on_rx_audio(self, s, seq, payload):
        dec = self._decoders.get(s.id)
        if dec is None:
            return
        for f in unpack(payload):
            try:
                self.audio.add_voice(s.id, dec.decode(f, FRAME * 3))
            except Exception:
                pass

    def on_rx_end(self, s):
        with self._lock:
            t = self._rx.pop(s.id, None)
            self._decoders.pop(s.id, None)
            if t is None:
                return
            self._last_talker = f"{t[0]} (private)" if t[1] else t[0]
            self._last_talker_time = time.time()
            if t[1]:
                self._touch_private()
            idle = not self._rx
        self.audio.end_voice(s.id)
        if idle and self.cfg.get("rx_tones"):
            self.audio.play("rx_end")

    def on_message(self, m):
        p = A.decode(m.payload, m.sender_name)
        now = time.time()
        with self._lock:
            if p.msg_id:
                if p.msg_id in self._seen_ids:
                    return
                self._seen_ids[p.msg_id] = now
            if not p.text and p.level == A.TEXT:
                return
            where = m.talkgroup.name if m.talkgroup else "Private"
            if p.quiet_radio_status:
                e = A.Entry.now(A.TEXT, p.text, p.sender, where)
                self._add_history(e)
        if p.quiet_radio_status:
            self.events.put(("text", e))
            self.events.put(("message", f"{p.sender}: {p.text}"))
            return
        with self._lock:
            level = A.NOTICE if (p.level == A.TEXT and m.talkgroup is None) else p.level
            e = A.Entry.now(p.level, p.text, p.sender, where)
            self._add_history(e)
            self._unread += 1
            if level == A.ALARM or (level == A.NOTICE and (self._alert is None or self._alert.level != A.ALARM)):
                self._alert = A.Entry.now(level, p.text, p.sender, where)
        if level == A.ALARM:
            if self.cfg.get("alert_sound"):
                self.audio.siren(max(1, int(self.cfg.get("alert_duration") or 10)))
        elif level == A.NOTICE and not self.audio.siren_on and self.cfg.get("alert_sound"):
            self.audio.play("notice")
        self.events.put(("alert" if level != A.TEXT else "text", self._alert if level != A.TEXT else e))

    def on_servers_learned(self, urls):
        self.cfg.add_learned_servers(urls)

    def on_identity_changed(self):
        n = self.node
        if n is not None:
            self._save_identity(n.id)

    def log(self, msg):
        if os.environ.get("MESH_PTT_DEBUG"):
            print("[mesh]", msg)

    # ================================================================= alerts and messages
    def dismiss_alert(self):
        with self._lock:
            self._alert = None
        self.audio.stop_siren()

    def mark_read(self):
        with self._lock:
            self._unread = 0

    def send_alert(self, text: str, level: str, target: str = A.TARGET_CURRENT) -> str:
        """Returns "sent", "offline", "too_soon", "no_target", "empty", "no_recipients"."""
        text = (text or "").strip()
        if not text:
            return "empty"
        n = self.node
        if n is None:
            return "offline"
        if target and target.lower() == A.TARGET_ALL:
            tgs, where = list(self._talkgroups), "all talkgroups"
        elif target:
            tgs = [t for t in self._talkgroups if t.name.lower() == target.strip().lower()]
            where = target
        else:
            cur = self._cur_tg()
            tgs, where = ([cur] if cur else []), (cur.name if cur else "")
        if not tgs:
            return "no_target"
        now = time.time()
        with self._lock:
            if now - self._last_sent < 1.0 or (level == A.ALARM and now - self._last_alarm_sent < 5.0):
                return "too_soon"
            self._last_sent = now
            if level == A.ALARM:
                self._last_alarm_sent = now
        msg_id = A.new_id()
        body = A.encode(level, text, msg_id)
        count = sum(n.send_message(Target(talkgroup=t), body) for t in tgs)
        with self._lock:
            self._seen_ids[msg_id] = now
            self._add_history(A.Entry.now(level, text, self.cfg.username, where, outgoing=True))
        if level != A.TEXT:
            self.audio.play("sent")
        return "sent" if count else "no_recipients"

    def send_private(self, peer, text: str, level: str = A.TEXT) -> str:
        text = (text or "").strip()
        if not text:
            return "empty"
        n = self.node
        if n is None:
            return "offline"
        msg_id = A.new_id()
        if n.send_message(Target(node=peer.node_id), A.encode(level, text, msg_id)) == 0:
            return "no_recipients"
        with self._lock:
            self._seen_ids[msg_id] = time.time()
            self._add_history(A.Entry.now(level, text, self.cfg.username, f"Private → {peer.display_name}",
                                          outgoing=True))
        return "sent"

    def _add_history(self, e):
        self._history.insert(0, e)
        del self._history[HISTORY_MAX:]
        if len(self._seen_ids) > 500:
            for k in list(self._seen_ids)[:100]:
                del self._seen_ids[k]

    # ================================================================= state
    def snapshot_state(self) -> str:
        n = self.node
        if n is None:
            return CONNECTING if self._starting else OFFLINE
        # The radio works whenever it's on: without a server it still reaches radios on the local
        # network, fixed peers and relays. The server's state is shown separately.
        return ONLINE

    def peers(self, tg: Talkgroup | None = None) -> list:
        n = self.node
        if n is None:
            return []
        tag = bytes.fromhex(tg.path) if tg else None
        out = [p for p in n.peer_list() if tag is None or p.in_talkgroup(tag)]
        out.sort(key=lambda p: (not p.online, p.display_name.lower()))
        return out

    def snapshot(self) -> Snapshot:
        state = self.snapshot_state()
        n = self.node
        with self._lock:
            s = Snapshot(state=state, error=self._error,
                         talking_self=self._talking, last_talker=self._last_talker,
                         last_talker_time=self._last_talker_time, alert=self._alert, history=list(self._history),
                         unread=self._unread, private_name=self._private[1] if self._private else None)
            if n is not None:
                peers = n.peer_list()
                s.peers = peers
                s.node_id = n.id.node_id.hex()
                s.network_id = n.cfg.mesh.network_id.hex()
                srv, links = n.server_name(), n.link_count()
                s.via = (f"{srv} + {links} direct" if srv and links else srv or
                         (f"{links} direct link{'s' if links != 1 else ''}" if links else "local mesh only"))
                s.server_status = n.server_status()
                for i, t in enumerate(self._talkgroups):
                    members = [p for p in peers if p.in_talkgroup(t.tag)]
                    tg = Talkgroup(i, t.name, t.tag_hex, 0, len(members), sum(1 for p in members if p.online))
                    s.talkgroups.append(tg)
                    if t.tag_hex == self._current:
                        s.current = tg
            talkers = [f"{v[0]} (private)" if v[1] else v[0] for v in self._rx.values()]
            s.talkers = len(talkers)
            s.talker = talkers[-1] if talkers else None
        return s

    def _tick_loop(self):
        while not self._stop.wait(0.2):
            try:
                limit = int(self.cfg.get("tx_timeout") or 0)
                if self._talking and limit > 0 and time.monotonic() - self._tx_started > limit:
                    self._set_talking(False)
                    self.audio.play("denied")
                    self.events.put(("message", "Transmit time limit reached"))
                with self._lock:
                    if self._private is not None and not self._talking and time.time() > self._private_until \
                            and not any(v[1] for v in self._rx.values()):
                        self._private = None
                    elif self._private is not None and int(time.time()) % 10 == 0:
                        n = self.node
                        if n is not None:
                            n.private_call_tick()
            except Exception as e:  # never let the radio thread die
                print("[radio] tick error:", repr(e))

    def debug_state(self) -> str:
        n = self.node
        return n.describe_links() if n else "offline"
