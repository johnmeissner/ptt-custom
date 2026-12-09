"""Settings, admin policy, mesh key, talkgroups and coordination servers.

User settings live in ``settings.json`` in the app's data folder. An administrator can set any
of them, plus the mesh key, talkgroups, servers and alert buttons, with a *policy* — the
desktop equivalent of the Android app's MDM managed configuration, using the same key names:

* ``%ProgramData%\\Mesh PTT\\policy.json`` (deploy with Intune, GPO, SCCM, …), and/or
* registry ``HKLM\\SOFTWARE\\Policies\\Radiomesh\\MeshPTT``: one value per key (REG_SZ / REG_DWORD),
  or a REG_SZ value ``Policy`` holding the whole JSON document. Registry values win.

Keys present in the policy override the user's settings and are locked in Settings while
``lock_managed_settings`` is true (the default).
"""
from __future__ import annotations

import json
import os
import sys
import threading
import random
from dataclasses import dataclass, field

APP_DIR_NAME = "Mesh PTT"


def data_dir() -> str:
    d = os.environ.get("MESH_PTT_HOME")
    if not d:
        if sys.platform == "win32":
            d = os.path.join(os.environ.get("APPDATA") or os.path.expanduser("~"), APP_DIR_NAME)
        else:
            d = os.path.join(os.path.expanduser("~"), ".config", "mesh-ptt")
    os.makedirs(d, exist_ok=True)
    return d


def policy_file() -> str:
    p = os.environ.get("MESH_PTT_POLICY")
    if p:
        return p
    if sys.platform == "win32":
        return os.path.join(os.environ.get("ProgramData", r"C:\ProgramData"), APP_DIR_NAME, "policy.json")
    return "/etc/mesh-ptt/policy.json"


DEFAULTS: dict = {
    "defaultUsername": "",
    "auto_connect_last": True,  # turn the radio on when the app starts
    "lan_discovery": True,
    "mesh_relay": True,
    "direct_private_calls": True,
    "use_learned_servers": True,
    "mesh_peers": "",
    "mesh_udp_port": 7480,
    "prekey_retention_hours": 24,
    "scan_all_talkgroups": False,
    "private_call_hang": 30,
    "audio_per_packet": 2,
    "togglePtt": False,
    "space_ptt": True,          # desktop: hold Space in the window to talk
    "ptt_hotkey": "",           # desktop: global hold-to-talk key, e.g. "f8", "ctrl_r", "pause"
    "tx_tones": True,
    "rx_tones": True,
    "tx_timeout": 0,
    "input_bitrate": 16000,
    "inputVolume": 100,
    "output_volume": 100,       # desktop
    "input_device": "",         # desktop: device name, "" = system default
    "output_device": "",
    "start_on_boot": False,     # desktop: start with Windows
    "minimize_to_tray": True,   # desktop: closing the window keeps the radio running
    "alert_enabled": True,
    "alert_sound": True,
    "alert_duration": 10,
    "alerts_tab": True,
    "alert_free_text": True,
    "alert_free_text_level": "choose",
    "ble_ptt_enabled": False,
    "ble_ptt_device_name": "BS-22;B01;B02PTT;PTT-",
}

# Policy-only keys (not user settings)
POLICY_ONLY = ("mesh_key", "managed_talkgroups", "allow_user_talkgroups", "managed_servers", "alert_buttons",
               "allow_user_servers", "lock_managed_settings", "hide_settings")


def _read_json(path: str):
    try:
        with open(path, encoding="utf-8-sig") as f:
            return json.load(f)
    except FileNotFoundError:
        return None
    except (OSError, ValueError) as e:
        print(f"[config] can't read {path}: {e}", file=sys.stderr)
        return None


def _read_registry_policy() -> dict:
    if sys.platform != "win32":
        return {}
    out: dict = {}
    try:
        import winreg

        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Policies\Radiomesh\MeshPTT") as k:
            i = 0
            while True:
                try:
                    name, value, _t = winreg.EnumValue(k, i)
                except OSError:
                    break
                i += 1
                if name.lower() == "policy" and isinstance(value, str):
                    try:
                        doc = json.loads(value)
                        if isinstance(doc, dict):
                            out.update(doc)
                    except ValueError:
                        print("[config] registry Policy value is not valid JSON", file=sys.stderr)
                    continue
                if isinstance(value, str) and value[:1] in "[{":
                    try:
                        value = json.loads(value)
                    except ValueError:
                        pass
                out[name] = value
    except OSError:
        pass
    return out


def _coerce(key: str, value):
    """Policy values (registry DWORDs, strings) into the type of the default."""
    d = DEFAULTS.get(key)
    try:
        if isinstance(d, bool):
            if isinstance(value, str):
                return value.strip().lower() in ("1", "true", "yes", "on")
            return bool(value)
        if isinstance(d, int):
            return int(value)
    except (TypeError, ValueError):
        return d
    return value


@dataclass
class Server:
    """A coordination server."""
    key: str
    url: str
    name: str = ""
    token: str = ""
    pin: str = ""
    managed: bool = False

    @property
    def display_name(self) -> str:
        return self.name or self.url.split("://", 1)[-1]


@dataclass
class TalkgroupEntry:
    """A talkgroup: a name and the key that decides who is in it."""
    key: str
    name: str
    secret: str
    default: bool = False
    managed: bool = False


def _norm_url(u: str) -> str:
    s = (u or "").strip().rstrip("/")
    if s and "://" not in s:
        s = "https://" + s
    return s


class Config:
    """Thread-safe settings + policy + servers."""

    def __init__(self):
        self._lock = threading.RLock()
        self.dir = data_dir()
        self._settings_path = os.path.join(self.dir, "settings.json")
        self._servers_path = os.path.join(self.dir, "servers.json")
        self._state_path = os.path.join(self.dir, "state.json")
        self._trust_path = os.path.join(self.dir, "trusted-servers.json")
        self.settings: dict = dict(DEFAULTS)
        stored = _read_json(self._settings_path) or {}
        self.settings.update(stored)
        if stored and int(stored.get("settings_version") or 1) < 2:
            # 1.0.27: alarm default 5 → 10 s. Older builds saved every default, so a stored 5
            # is almost always the old default rather than a choice.
            if stored.get("alert_duration") == 5:
                self.settings["alert_duration"] = 10
            self.settings["settings_version"] = 2
            _write_json(self._settings_path, self.settings)
        else:
            self.settings.setdefault("settings_version", 2)
        self.state: dict = _read_json(self._state_path) or {}
        self.policy: dict = {}
        self.reload_policy()
        if not self.get("defaultUsername"):
            self.settings["defaultUsername"] = "PC-%04d" % random.randint(0, 9999)
            self.save()

    # ----------------------------------------------------------------- policy
    def reload_policy(self) -> bool:
        """Re-reads the policy; returns True if it changed."""
        p = {}
        doc = _read_json(policy_file())
        if isinstance(doc, dict):
            p.update(doc)
        p.update(_read_registry_policy())
        with self._lock:
            changed = p != self.policy
            self.policy = p
        return changed

    @property
    def managed(self) -> bool:
        return bool(self.policy)

    def is_locked(self, key: str) -> bool:
        return bool(self.policy.get("lock_managed_settings", True)) and key in self.policy

    def get(self, key: str):
        with self._lock:
            if key in self.policy and key in DEFAULTS:
                if key == "defaultUsername" and not self.policy[key]:
                    return self.settings.get(key, "")
                return _coerce(key, self.policy[key])
            return self.settings.get(key, DEFAULTS.get(key))

    def set(self, key: str, value):
        with self._lock:
            if self.is_locked(key):
                return
            self.settings[key] = value
            self.save()

    def save(self):
        with self._lock:
            _write_json(self._settings_path, self.settings)

    def save_state(self):
        with self._lock:
            _write_json(self._state_path, self.state)

    @property
    def username(self) -> str:
        return (self.get("defaultUsername") or "").strip() or "PC"

    def allow_user_servers(self) -> bool:
        return bool(_coerce_bool(self.policy.get("allow_user_servers", True)))

    def hide_settings(self) -> bool:
        return bool(_coerce_bool(self.policy.get("hide_settings", False)))

    # ----------------------------------------------------------------- alert buttons
    def alert_buttons_managed(self) -> bool:
        """True when the policy sets the quick-message buttons (the user can't edit them)."""
        return "alert_buttons" in self.policy

    def user_alert_buttons(self):
        """The user's own quick-message list, or None for the built-in buttons."""
        v = self.settings.get("user_alert_buttons")
        return v if isinstance(v, list) else None

    def set_user_alert_buttons(self, buttons):
        with self._lock:
            if buttons is None:
                self.settings.pop("user_alert_buttons", None)
            else:
                self.settings["user_alert_buttons"] = list(buttons)
            self.save()

    # ----------------------------------------------------------------- mesh key
    def mesh_key_managed(self) -> bool:
        return bool(str(self.policy.get("mesh_key") or "").strip())

    def mesh_key(self) -> str:
        if self.mesh_key_managed():
            return str(self.policy["mesh_key"]).strip()
        return str(self.settings.get("mesh_key") or "").strip()

    def set_mesh_key(self, text: str):
        with self._lock:
            self.settings["mesh_key"] = text.strip()
            self.save()

    # ----------------------------------------------------------------- talkgroups
    def allow_user_talkgroups(self) -> bool:
        return _coerce_bool(self.policy.get("allow_user_talkgroups", True))

    def managed_talkgroups(self) -> list:
        out, seen = [], set()
        for b in self.policy.get("managed_talkgroups") or []:
            if not isinstance(b, dict):
                continue
            name, secret = str(b.get("name") or "").strip(), str(b.get("key") or "").strip()
            if not name or not secret or name.lower() in seen:
                continue
            seen.add(name.lower())
            out.append(TalkgroupEntry("m:" + name.lower(), name, secret, _coerce_bool(b.get("default", False)), True))
        return out

    def user_talkgroups(self) -> list:
        out = []
        for d in self.settings.get("talkgroups") or []:
            try:
                out.append(TalkgroupEntry(d["key"], d["name"], d["secret"], bool(d.get("default"))))
            except (KeyError, TypeError):
                continue
        return out

    def talkgroups(self) -> list:
        t = self.managed_talkgroups()
        if self.allow_user_talkgroups():
            t += self.user_talkgroups()
        return t

    def _write_talkgroups(self, lst):
        self.settings["talkgroups"] = [{"key": t.key, "name": t.name, "secret": t.secret, "default": t.default}
                                       for t in lst]
        self.save()

    def save_user_talkgroup(self, tg: TalkgroupEntry):
        with self._lock:
            lst = self.user_talkgroups()
            if tg.default:
                for t in lst:
                    t.default = False
            if not tg.key:
                tg.key = "u:%08x" % random.getrandbits(32)
                lst.append(tg)
            else:
                lst = [tg if t.key == tg.key else t for t in lst]
            self._write_talkgroups(lst)
        return tg

    def delete_user_talkgroup(self, key: str):
        with self._lock:
            self._write_talkgroups([t for t in self.user_talkgroups() if t.key != key])

    def move_user_talkgroup(self, key: str, delta: int):
        with self._lock:
            lst = self.user_talkgroups()
            i = next((i for i, t in enumerate(lst) if t.key == key), None)
            if i is None or not 0 <= i + delta < len(lst):
                return
            lst[i], lst[i + delta] = lst[i + delta], lst[i]
            self._write_talkgroups(lst)

    # ----------------------------------------------------------------- coordination servers
    def managed_servers(self) -> list:
        out, seen = [], set()
        for b in self.policy.get("managed_servers") or []:
            if not isinstance(b, dict):
                continue
            url = _norm_url(str(b.get("url") or b.get("host") or ""))
            if not url or url.lower() in seen:
                continue
            seen.add(url.lower())
            out.append(Server(key="m:" + url.lower(), url=url, name=str(b.get("server_name") or b.get("name") or ""),
                              token=str(b.get("token") or ""), pin=str(b.get("pin_sha256") or ""), managed=True))
        return out

    def user_servers(self) -> list:
        raw = _read_json(self._servers_path) or []
        out = []
        for d in raw:
            try:
                out.append(Server(key=d["key"], url=d["url"], name=d.get("name", ""), token=d.get("token", ""),
                                  pin=d.get("pin", "")))
            except (KeyError, TypeError):
                continue
        return out

    def servers(self) -> list:
        s = self.managed_servers()
        if self.allow_user_servers():
            s += self.user_servers()
        return s

    def _write_servers(self, lst):
        _write_json(self._servers_path, [{"key": s.key, "url": s.url, "name": s.name, "token": s.token,
                                          "pin": s.pin} for s in lst])

    def save_user_server(self, srv: Server):
        with self._lock:
            srv.url = _norm_url(srv.url)
            lst = self.user_servers()
            if not srv.key:
                srv.key = "u:%08x" % random.getrandbits(32)
                lst.append(srv)
            else:
                lst = [srv if s.key == srv.key else s for s in lst]
            self._write_servers(lst)
        return srv

    def delete_user_server(self, key: str):
        with self._lock:
            self._write_servers([s for s in self.user_servers() if s.key != key])

    def learned_servers(self) -> list:
        return list(self.state.get("learned_servers") or [])

    def add_learned_servers(self, urls):
        with self._lock:
            cur = self.learned_servers()
            new = [u for u in urls if u not in cur]
            if new:
                self.state["learned_servers"] = cur + new
                self.save_state()

    def forget_learned_servers(self):
        with self._lock:
            self.state["learned_servers"] = []
            self.save_state()

    # ----------------------------------------------------------------- mesh configuration
    def identity_path(self) -> str:
        return os.path.join(self.dir, "identity.bin")

    def static_peers(self) -> list:
        import re

        out = []
        for part in re.split(r"[;,\s]+", str(self.get("mesh_peers") or "")):
            part = part.strip()
            if not part:
                continue
            host, _, port = part.rpartition(":") if part.count(":") == 1 else (part, "", "")
            try:
                out.append((host or part, int(port) if port else 7480))
            except ValueError:
                continue
        return out

    def current_talkgroup(self):
        return self.state.get("current_talkgroup")

    def set_current_talkgroup(self, tag_hex: str):
        with self._lock:
            self.state["current_talkgroup"] = tag_hex
            self.save_state()


def _coerce_bool(v) -> bool:
    if isinstance(v, str):
        return v.strip().lower() in ("1", "true", "yes", "on")
    return bool(v)


def _write_json(path: str, data):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2)
    os.replace(tmp, path)
