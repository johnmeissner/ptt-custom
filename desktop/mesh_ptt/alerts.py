"""Alerts and messages: the same content format as the Android app (AlertMessage.java).

Inside the mesh's encrypted envelope a message is JSON::

    {"v":1,"level":"alarm|notice|text","text":"...","id":"3fa9c2d1"}

Types: ``alarm`` (siren + banner until dismissed), ``notice`` (chime + banner), ``text`` (silent).
"""
from __future__ import annotations

import html
import re
import secrets
import time
from dataclasses import dataclass
from html.parser import HTMLParser
from urllib.parse import quote, unquote

ALARM, NOTICE, TEXT = "alarm", "notice", "text"
RADIO_TX = "radio_tx"
ALARM_PREFIX = "\U0001F6A8 ALERT:"
NOTICE_PREFIX = "\U0001F4E2 NOTICE:"
_MARKER = re.compile(r"<!--\s*rmptt:(alarm|notice|text):v1;([^>]*?)\s*-->")
_LEGACY = "[ptt-alert]"  # Radiomesh PTT 1.0.16
_LEGACY_FROM = re.compile(r"ALERT from (.+?)\s*\[ptt-alert\]", re.I)

TARGET_CURRENT = ""
TARGET_ALL = "all"


def parse_level(s, default=NOTICE) -> str:
    s = (s or "").strip().lower()
    if s in ("alarm", "alert", "emergency"):
        return ALARM
    if s in ("notice", "notify", "chime"):
        return NOTICE
    if s in ("text", "message", "silent"):
        return TEXT
    return default


def new_id() -> str:
    return secrets.token_hex(4)


def encode(level: str, text: str, msg_id: str) -> bytes:
    import json
    return json.dumps({"v": 1, "level": level, "text": (text or "").strip(), "id": msg_id},
                      separators=(",", ":")).encode("utf-8")


def decode(payload: bytes, sender: str) -> "Parsed":
    import json
    raw = payload.decode("utf-8", "replace")
    try:
        o = json.loads(raw)
        if not isinstance(o, dict):
            raise ValueError
        return Parsed(parse_level(o.get("level"), TEXT), str(o.get("text") or "").strip(), sender,
                      str(o["id"]) if o.get("id") else None, o.get("kind") or None, o.get("status") or None)
    except ValueError:
        return Parsed(TEXT, raw.strip(), sender, None)


def format_message(level: str, text: str, sender: str, msg_id: str) -> str:
    esc = html.escape(text.strip(), quote=False).replace("\n", "<br/>")
    marker = f"<!--rmptt:{level}:v1;from={quote(sender or '', safe='')};id={msg_id}-->"
    if level == ALARM:
        return marker + f'<b><span style="color:#e53935">{ALARM_PREFIX}</span> {esc}</b>'
    if level == NOTICE:
        return marker + f'<b><span style="color:#ff8f00">{NOTICE_PREFIX}</span></b> {esc}'
    return marker + esc


class _Text(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.parts = []

    def handle_starttag(self, tag, attrs):
        if tag in ("br", "p", "div"):
            self.parts.append("\n")

    def handle_data(self, data):
        self.parts.append(data)


def to_plain(fragment: str) -> str:
    p = _Text()
    p.feed(fragment)
    p.close()
    return re.sub(r"[ \t]+", " ", "".join(p.parts)).replace(" ", " ").strip()


@dataclass
class Parsed:
    level: str
    text: str
    sender: str
    msg_id: str | None
    kind: str | None = None      # "radio_tx": a radio gateway's notice about a transmission
    status: str | None = None    # for radio_tx: queued, sent, failed

    @property
    def quiet_radio_status(self) -> bool:
        """A radio gateway saying a transmission is queued or went out late: a status line, no chime."""
        return self.kind == RADIO_TX and self.status != "failed"


def parse_message(raw: str, actor_name: str) -> Parsed:
    raw = raw or ""
    level, sender, msg_id = TEXT, actor_name, None
    m = _MARKER.search(raw)
    if m:
        level = m.group(1)
        for kv in m.group(2).split(";"):
            k, _, v = kv.partition("=")
            k, v = k.strip(), v.strip()
            if k == "from" and v:
                sender = unquote(v)
            elif k == "id" and re.fullmatch(r"[0-9a-fA-F]{4,32}", v):
                msg_id = v.lower()
    plain = to_plain(re.sub(r"<!--.*?-->", "", raw, flags=re.S))
    if level == TEXT and _LEGACY in plain.lower():
        lm = _LEGACY_FROM.search(plain)
        return Parsed(ALARM, "", lm.group(1).strip() if lm else actor_name, None)
    for prefix, lvl in ((ALARM_PREFIX, ALARM), (NOTICE_PREFIX, NOTICE)):
        i = plain.find(prefix)
        if i >= 0:
            if level == TEXT:
                level = lvl
            plain = plain[i + len(prefix):]
            break
    return Parsed(level, plain.strip(), sender or "?", msg_id)


@dataclass
class Preset:
    label: str
    text: str
    level: str
    target: str = TARGET_CURRENT
    confirm: bool = False


DEFAULT_PRESETS = [
    Preset("Emergency", "Emergency — need immediate assistance", ALARM, confirm=True),
    Preset("Need backup", "Requesting backup at my location", ALARM, confirm=True),
    Preset("Return to base", "All units return to base", NOTICE),
    Preset("All clear", "All clear — situation resolved", NOTICE),
]
EMERGENCY_TEXT = DEFAULT_PRESETS[0].text


def _presets_from(items) -> list:
    out = []
    for b in items or []:
        if not isinstance(b, dict):
            continue
        text = str(b.get("text") or "").strip() or str(b.get("label") or "").strip()
        if not text:
            continue
        label = str(b.get("label") or "").strip() or text
        level = parse_level(b.get("level"), NOTICE)
        confirm = b.get("confirm")
        if isinstance(confirm, str):
            confirm = confirm.strip().lower() in ("1", "true", "yes", "on")
        out.append(Preset(label, text, level, str(b.get("target") or "").strip(),
                          bool(confirm) if confirm is not None else level == ALARM))
    return out


def load_presets(policy: dict, user=None) -> list:
    """``alert_buttons`` from the policy (an empty list hides them); else the user's own list
    (edited in the app); else the defaults."""
    if "alert_buttons" in policy:
        return _presets_from(policy.get("alert_buttons"))
    if isinstance(user, list):
        return _presets_from(user)
    return list(DEFAULT_PRESETS)


def presets_to_json(presets) -> list:
    return [{"label": p.label, "text": p.text, "level": p.level, "target": p.target, "confirm": p.confirm}
            for p in presets]


@dataclass
class Entry:
    """A line in the message history."""
    level: str
    text: str
    sender: str
    talkgroup: str | None
    when: float
    outgoing: bool = False

    @staticmethod
    def now(level, text, sender, talkgroup, outgoing=False) -> "Entry":
        return Entry(level, text, sender, talkgroup, time.time(), outgoing)
