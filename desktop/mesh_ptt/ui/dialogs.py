"""Settings, coordination servers, talkgroups/keys and mesh key dialogs."""
from __future__ import annotations

import os
import sys

from PySide6.QtCore import Qt
from PySide6.QtGui import QDesktopServices
from PySide6.QtCore import QUrl
from PySide6.QtWidgets import (QApplication, QButtonGroup, QCheckBox, QComboBox, QDialog, QDialogButtonBox, QFormLayout,
                               QGroupBox, QHBoxLayout, QLabel, QLineEdit, QListWidget, QListWidgetItem,
                               QMessageBox, QPlainTextEdit, QPushButton, QRadioButton, QScrollArea, QSlider,
                               QSpinBox, QVBoxLayout, QWidget)

from .. import __version__, audio
from .. import alerts as A
from ..config import Server, TalkgroupEntry
from ..mesh import core as MC
from ..hotkey import KEY_CHOICES
from . import style as S

LOCKED_TIP = "Set by your organization"


class SettingsDialog(QDialog):
    def __init__(self, parent, cfg, ctl):
        super().__init__(parent)
        self.cfg, self.ctl = cfg, ctl
        self.setWindowTitle("Settings")
        self.resize(500, 700)
        outer = QVBoxLayout(self)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        body = QWidget()
        scroll.setWidget(body)
        self.v = QVBoxLayout(body)
        outer.addWidget(scroll)
        self.widgets = {}

        g = self._group("General")
        self._text(g, "defaultUsername", "Your name")
        self._check(g, "auto_connect_last", "Turn the radio on when the app starts")
        self._check(g, "start_on_boot", "Start with Windows" if sys.platform == "win32" else "Start at login")
        self._check(g, "minimize_to_tray", "Keep running in the tray when closed")

        g = self._group("Mesh")
        self._check(g, "scan_all_talkgroups", "Hear all talkgroups, not just the selected one")
        self._check(g, "lan_discovery", "Find other radios on this network (works without internet)")
        self._check(g, "mesh_relay", "Relay for radios that can't reach a server")
        self._check(g, "direct_private_calls", "Direct (hole-punched) private calls")
        self._check(g, "use_learned_servers", "Fall back to servers learned from the federation")
        self._combo(g, "private_call_hang", "Private call ends after",
                    [(10, "10 s of silence"), (30, "30 s of silence"), (60, "1 min of silence"),
                     (300, "5 min of silence")])
        self._text(g, "mesh_peers", "Fixed peers (host:port; …)")
        self._combo(g, "prekey_retention_hours", "Keep decryption keys",
                    [(2, "2 hours (strongest forward secrecy)"), (12, "12 hours"), (24, "24 hours"),
                     (72, "3 days"), (168, "7 days")])
        self._text(g, "mesh_udp_port", "Mesh UDP port")

        g = self._group("Push-to-talk")
        self._combo(g, "ptt_hotkey", "Global PTT key", KEY_CHOICES,
                    "Works while the window is in the background")
        self._check(g, "space_ptt", "Hold Space in the window to talk")
        self._check(g, "togglePtt", "Toggle mode (press to talk, press to stop)")
        self._check(g, "tx_tones", "Talk-permit tones")
        self._check(g, "rx_tones", "Tones when others start/stop talking")
        self._combo(g, "tx_timeout", "Transmit time limit",
                    [(0, "Off"), (30, "30 seconds"), (60, "1 minute"), (120, "2 minutes"), (300, "5 minutes")])

        g = self._group("Audio")
        ins, outs = audio.devices()
        self._combo(g, "input_device", "Microphone", [("", "System default")] + [(n, n) for n in ins])
        self._combo(g, "output_device", "Speaker", [("", "System default")] + [(n, n) for n in outs])
        self._slider(g, "inputVolume", "Microphone volume", 0, 200)
        self._slider(g, "output_volume", "Speaker volume", 0, 200)
        self._combo(g, "input_bitrate", "Voice quality",
                    [(12000, "Low (12 kbit/s)"), (16000, "Standard (16 kbit/s)"), (24000, "Good (24 kbit/s)"),
                     (32000, "High (32 kbit/s)")])
        self._combo(g, "audio_per_packet", "Packet size",
                    [(1, "20 ms (lowest latency)"), (2, "40 ms (recommended)"), (3, "60 ms (fewest packets)")])

        g = self._group("Alerts")
        self._check(g, "alerts_tab", "Alerts tab (preset and custom messages)")
        self._check(g, "alert_enabled", "Hold-to-alert button on the Radio tab")
        self._check(g, "alert_sound", "Alarm / chime for incoming alerts")
        self._combo(g, "alert_duration", "Alarm length",
                    [(3, "3 seconds"), (5, "5 seconds"), (10, "10 seconds"), (30, "30 seconds"), (60, "1 minute")])
        self._check(g, "alert_free_text", "Allow custom messages")
        self._combo(g, "alert_free_text_level", "Custom message type",
                    [("choose", "User chooses"), ("alarm", "Always alarm"), ("notice", "Always notice"),
                     ("text", "Always plain text")])

        g = self._group("Bluetooth speaker mic")
        self._check(g, "ble_ptt_enabled", "Use a Bluetooth PTT button / speaker mic")
        self._text(g, "ble_ptt_device_name", "Device names")
        note = QLabel("BTECH BS-22, Inrico B01/B02, PTT-Z01 and other Zello-compatible devices. For the mic's "
                      "audio, pair it in Windows Bluetooth settings and pick it as microphone and speaker above.")
        note.setWordWrap(True)
        note.setStyleSheet(f"color:{S.MUTED}; font-size:12px;")
        g.addRow(note)

        g = self._group("Advanced")
        b = QPushButton("Forget learned servers")
        b.clicked.connect(self._forget)
        g.addRow(b)
        b = QPushButton("Open data folder")
        b.clicked.connect(lambda: QDesktopServices.openUrl(QUrl.fromLocalFile(cfg.dir)))
        g.addRow(b)
        about = QLabel(f"Mesh PTT {__version__}\nPush-to-talk over an encrypted peer-to-peer mesh. GPLv3.\n"
                       f"{'Managed by your organization.' if cfg.managed else ''}")
        about.setStyleSheet(f"color:{S.MUTED};")
        g.addRow(about)
        self.v.addStretch(1)

        bb = QDialogButtonBox(QDialogButtonBox.Close)
        bb.rejected.connect(self.accept)
        outer.addWidget(bb)

    # ----------------------------------------------------------------- builders
    def _group(self, title):
        box = QGroupBox(title)
        form = QFormLayout(box)
        form.setLabelAlignment(Qt.AlignLeft)
        self.v.addWidget(box)
        return form

    def _lock(self, w, key):
        if self.cfg.is_locked(key):
            w.setEnabled(False)
            w.setToolTip(LOCKED_TIP)

    def _check(self, form, key, label):
        c = QCheckBox(label)
        c.setChecked(bool(self.cfg.get(key)))
        c.toggled.connect(lambda v: self._set(key, bool(v)))
        self._lock(c, key)
        form.addRow(c)

    def _text(self, form, key, label):
        e = QLineEdit(str(self.cfg.get(key) or ""))
        e.editingFinished.connect(lambda: self._set(key, e.text().strip()))
        self._lock(e, key)
        form.addRow(label, e)

    def _combo(self, form, key, label, choices, tip=None):
        c = QComboBox()
        c.setSizeAdjustPolicy(QComboBox.AdjustToMinimumContentsLengthWithIcon)
        c.setMinimumContentsLength(14)
        cur = self.cfg.get(key)
        idx = 0
        for i, (val, text) in enumerate(choices):
            c.addItem(text, val)
            if val == cur:
                idx = i
        if cur not in [v for v, _ in choices] and cur not in (None, ""):
            c.addItem(str(cur), cur)
            idx = c.count() - 1
        c.setCurrentIndex(idx)
        c.currentIndexChanged.connect(lambda i: self._set(key, c.itemData(i)))
        if tip:
            c.setToolTip(tip)
        self._lock(c, key)
        form.addRow(label, c)

    def _slider(self, form, key, label, lo, hi):
        row = QWidget()
        h = QHBoxLayout(row)
        h.setContentsMargins(0, 0, 0, 0)
        s = QSlider(Qt.Horizontal)
        s.setRange(lo, hi)
        s.setValue(int(self.cfg.get(key) or 100))
        val = QLabel(f"{s.value()} %")
        val.setFixedWidth(52)
        s.valueChanged.connect(lambda v: (val.setText(f"{v} %"), self._set(key, int(v))))
        h.addWidget(s, 1)
        h.addWidget(val)
        self._lock(s, key)
        form.addRow(label, row)

    def _set(self, key, value):
        self.cfg.set(key, value)
        self.ctl.setting_changed(key)

    def _forget(self):
        self.cfg.forget_learned_servers()
        QMessageBox.information(self, "Settings", "Learned servers forgotten.")


class ServerEditDialog(QDialog):
    def __init__(self, parent, server: Server | None):
        super().__init__(parent)
        self.setWindowTitle("Edit server" if server else "Add coordination server")
        self.server = server
        f = QFormLayout(self)
        self.url = QLineEdit(server.url if server else "")
        self.url.setPlaceholderText("https://ptt1.example.com")
        self.name = QLineEdit(server.name if server else "")
        self.name.setPlaceholderText("optional")
        self.token = QLineEdit(server.token if server else "")
        self.token.setEchoMode(QLineEdit.Password)
        self.token.setPlaceholderText("only if the server needs one")
        self.pin = QLineEdit(server.pin if server else "")
        self.pin.setPlaceholderText("only for self-signed servers")
        f.addRow("Address", self.url)
        f.addRow("Name", self.name)
        f.addRow("Access token", self.token)
        f.addRow("Certificate SHA-256", self.pin)
        bb = QDialogButtonBox(QDialogButtonBox.Save | QDialogButtonBox.Cancel)
        bb.accepted.connect(self._ok)
        bb.rejected.connect(self.reject)
        f.addRow(bb)

    def _ok(self):
        url = self.url.text().strip()
        if not url:
            QMessageBox.warning(self, self.windowTitle(), "Enter the server address.")
            return
        pin = self.pin.text().replace(":", "").strip()
        if pin and (len(pin) != 64 or any(c not in "0123456789abcdefABCDEF" for c in pin)):
            QMessageBox.warning(self, self.windowTitle(), "The certificate SHA-256 is 64 hex digits (or leave it empty).")
            return
        s = self.server or Server(key="", url="")
        s.url, s.name, s.token, s.pin = url, self.name.text().strip(), self.token.text().strip(), pin
        self.result_server = s
        self.accept()


class ServersDialog(QDialog):
    """Coordination servers: the radio uses the nearest one that answers and fails over."""

    def __init__(self, parent, cfg, on_change):
        super().__init__(parent)
        self.cfg, self.on_change = cfg, on_change
        self.setWindowTitle("Coordination servers")
        self.resize(460, 380)
        v = QVBoxLayout(self)
        note = QLabel("Servers connect radios anywhere and through NAT. Without one, the radio still reaches "
                      "radios on the same network. The nearest server that answers is used.")
        note.setWordWrap(True)
        note.setStyleSheet(f"color:{S.MUTED};")
        v.addWidget(note)
        self.list = QListWidget()
        self.list.itemSelectionChanged.connect(self._update)
        self.list.itemDoubleClicked.connect(lambda _i: self._edit())
        v.addWidget(self.list, 1)
        h = QHBoxLayout()
        self.b_add = QPushButton("Add")
        self.b_edit = QPushButton("Edit")
        self.b_del = QPushButton("Delete")
        self.b_test = QPushButton("Test connection")
        for b, fn in ((self.b_add, self._add), (self.b_edit, self._edit), (self.b_del, self._delete),
                      (self.b_test, self._test)):
            b.clicked.connect(fn)
            h.addWidget(b)
        h.addStretch(1)
        close = QPushButton("Close")
        close.clicked.connect(self.accept)
        h.addWidget(close)
        v.addLayout(h)
        self.b_add.setVisible(cfg.allow_user_servers())
        self._fill()

    def _fill(self):
        self.list.clear()
        for s in self.cfg.servers():
            it = QListWidgetItem(("🔒 " if s.managed else "") + f"{s.display_name}\n{s.url}")
            it.setData(Qt.UserRole, s)
            self.list.addItem(it)
        for u in self.cfg.learned_servers():
            it = QListWidgetItem(f"Learned from the federation\n{u}")
            it.setForeground(Qt.gray)
            self.list.addItem(it)
        self._update()

    def _cur(self):
        it = self.list.currentItem()
        return it.data(Qt.UserRole) if it else None

    def _update(self):
        s = self._cur()
        editable = s is not None and not s.managed
        self.b_edit.setEnabled(editable)
        self.b_del.setEnabled(editable)
        self.b_test.setEnabled(s is not None)

    def _test(self, server=None):
        """Step-by-step connection check (DNS, TCP, TLS, HTTP, WebSocket)."""
        import threading
        from PySide6.QtCore import QTimer
        from ..mesh.transport import ServerConfig, diagnose

        s = server or self._cur()
        if s is None:
            return
        box = QMessageBox(QMessageBox.Information, f"Testing {s.display_name}",
                          "Checking DNS, TCP, TLS, HTTP and WebSocket…", QMessageBox.Ok, self)
        box.setTextInteractionFlags(Qt.TextSelectableByMouse)
        result = {}
        threading.Thread(target=lambda: result.__setitem__(
            "r", diagnose(ServerConfig(s.url, s.name, s.token, s.pin))), daemon=True).start()
        timer = QTimer(box, interval=200)
        timer.timeout.connect(lambda: ("r" in result) and (box.setText(result["r"]), timer.stop()))
        timer.start()
        box.exec()

    def _add(self):
        d = ServerEditDialog(self, None)
        if d.exec():
            self.cfg.save_user_server(d.result_server)
            self._fill()
            self.on_change()
            self._test(d.result_server)

    def _edit(self):
        s = self._cur()
        if s is None or s.managed:
            return
        d = ServerEditDialog(self, s)
        if d.exec():
            self.cfg.save_user_server(d.result_server)
            self._fill()
            self.on_change()

    def _delete(self):
        s = self._cur()
        if s is None or s.managed:
            return
        if QMessageBox.question(self, "Delete server", f"Delete {s.display_name}?") == QMessageBox.Yes:
            self.cfg.delete_user_server(s.key)
            self._fill()
            self.on_change()


def _key_row(parent, edit: QLineEdit, editable: bool) -> QWidget:
    """Key field with Generate / Copy / Show."""
    w = QWidget()
    h = QHBoxLayout(w)
    h.setContentsMargins(0, 0, 0, 0)
    edit.setEchoMode(QLineEdit.Password)
    edit.setEnabled(editable)
    edit.setPlaceholderText("Key or passphrase (12+ characters)")
    h.addWidget(edit, 1)
    if editable:
        g = QPushButton("Generate")
        g.clicked.connect(lambda: (edit.setText(MC.generate_key()), edit.setEchoMode(QLineEdit.Normal)))
        h.addWidget(g)
        c = QPushButton("Copy")
        c.clicked.connect(lambda: QApplication.clipboard().setText(edit.text().strip()))
        h.addWidget(c)
    s = QPushButton("Show")
    s.setCheckable(True)
    s.toggled.connect(lambda on: edit.setEchoMode(QLineEdit.Normal if on else QLineEdit.Password))
    h.addWidget(s)
    return w


def _valid_key(text: str) -> str | None:
    t = (text or "").strip()
    if not t:
        return "Enter a key or passphrase."
    if len(t) < 12:
        return "Use at least 12 characters (or Generate a key)."
    return None


class MeshKeyDialog(QDialog):
    """Radios with the same mesh key form one private mesh."""

    def __init__(self, parent, cfg, on_change):
        super().__init__(parent)
        self.cfg, self.on_change = cfg, on_change
        managed = cfg.mesh_key_managed()
        self.setWindowTitle("Mesh key")
        self.resize(560, 200)
        v = QVBoxLayout(self)
        note = QLabel("The mesh key is set by your organization." if managed else
                      "Radios (Android and Windows) with the same mesh key form one private mesh: they find each "
                      "other, relay for each other and can call each other privately. Generate a key and share it "
                      "securely, or enter the one you were given.")
        note.setWordWrap(True)
        v.addWidget(note)
        self.key = QLineEdit("" if managed else cfg.mesh_key())
        if managed:
            self.key.setText("••••••••••••")
        v.addWidget(_key_row(self, self.key, not managed))
        cur = cfg.mesh_key()
        if cur:
            try:
                nid = MC.MeshKeys.from_text(cur).network_id.hex()
                lab = QLabel(f"Network ID (safe to share with server admins): {nid}")
                lab.setTextInteractionFlags(Qt.TextSelectableByMouse)
                lab.setStyleSheet(f"color:{S.MUTED}; font-size:12px;")
                v.addWidget(lab)
            except ValueError:
                pass
        bb = QDialogButtonBox(QDialogButtonBox.Close if managed else QDialogButtonBox.Save | QDialogButtonBox.Cancel)
        bb.accepted.connect(self._ok)
        bb.rejected.connect(self.reject)
        v.addWidget(bb)

    def _ok(self):
        err = _valid_key(self.key.text())
        if err:
            QMessageBox.warning(self, "Mesh key", err)
            return
        self.cfg.set_mesh_key(self.key.text())
        self.accept()
        self.on_change()


class TalkgroupEditDialog(QDialog):
    def __init__(self, parent, tg: TalkgroupEntry | None):
        super().__init__(parent)
        ro = tg is not None and tg.managed
        self.tg = tg
        self.setWindowTitle("Talkgroup" if ro else "Edit talkgroup" if tg else "Add talkgroup")
        self.resize(560, 220)
        f = QFormLayout(self)
        note = QLabel("This talkgroup is set by your organization." if ro else
                      "Everyone who should hear this talkgroup needs the same key; the name is only a label. "
                      "Generate a key and share it securely, or agree on a long passphrase.")
        note.setWordWrap(True)
        f.addRow(note)
        self.name = QLineEdit(tg.name if tg else "")
        self.name.setEnabled(not ro)
        f.addRow("Name", self.name)
        self.key = QLineEdit("••••••••••••" if ro else (tg.secret if tg else ""))
        f.addRow("Key", _key_row(self, self.key, not ro))
        self.default = QCheckBox("Select when the radio starts")
        self.default.setChecked(bool(tg and tg.default))
        self.default.setEnabled(not ro)
        f.addRow(self.default)
        bb = QDialogButtonBox(QDialogButtonBox.Close if ro else QDialogButtonBox.Save | QDialogButtonBox.Cancel)
        bb.accepted.connect(self._ok)
        bb.rejected.connect(self.reject)
        f.addRow(bb)

    def _ok(self):
        if not self.name.text().strip():
            QMessageBox.warning(self, self.windowTitle(), "Enter a name.")
            return
        err = _valid_key(self.key.text())
        if err:
            QMessageBox.warning(self, self.windowTitle(), err)
            return
        t = self.tg or TalkgroupEntry(key="", name="", secret="")
        t.name, t.secret, t.default = self.name.text().strip(), self.key.text().strip(), self.default.isChecked()
        self.result_tg = t
        self.accept()


class TalkgroupsDialog(QDialog):
    """Talkgroups (name + key) and the mesh key."""

    def __init__(self, parent, cfg, on_change):
        super().__init__(parent)
        self.cfg, self.on_change = cfg, on_change
        self.setWindowTitle("Talkgroups & keys")
        self.resize(460, 420)
        v = QVBoxLayout(self)
        mk = QPushButton("Mesh key…")
        mk.clicked.connect(lambda: (MeshKeyDialog(self, cfg, on_change).exec(), self._update()))
        self.mk_state = QLabel("")
        h0 = QHBoxLayout()
        h0.addWidget(mk)
        h0.addWidget(self.mk_state, 1)
        v.addLayout(h0)
        v.addWidget(QLabel("Talkgroups: radios with the same talkgroup key hear each other."))
        self.list = QListWidget()
        self.list.itemSelectionChanged.connect(self._update)
        self.list.itemDoubleClicked.connect(lambda _i: self._edit())
        v.addWidget(self.list, 1)
        h = QHBoxLayout()
        self.b_add, self.b_edit = QPushButton("Add"), QPushButton("Edit")
        self.b_up, self.b_down, self.b_del = QPushButton("↑"), QPushButton("↓"), QPushButton("Delete")
        for b, fn in ((self.b_add, self._add), (self.b_edit, self._edit), (self.b_up, lambda: self._move(-1)),
                      (self.b_down, lambda: self._move(1)), (self.b_del, self._delete)):
            b.clicked.connect(fn)
            h.addWidget(b)
        h.addStretch(1)
        close = QPushButton("Close")
        close.clicked.connect(self.accept)
        h.addWidget(close)
        v.addLayout(h)
        self.b_add.setVisible(cfg.allow_user_talkgroups())
        self._fill()

    def _fill(self):
        self.list.clear()
        for t in self.cfg.talkgroups():
            it = QListWidgetItem(("🔒 " if t.managed else "") + t.name + ("  ★" if t.default else ""))
            it.setData(Qt.UserRole, t)
            self.list.addItem(it)
        self._update()

    def _cur(self):
        it = self.list.currentItem()
        return it.data(Qt.UserRole) if it else None

    def _update(self):
        t = self._cur()
        editable = t is not None and not t.managed
        self.b_edit.setEnabled(t is not None)
        for b in (self.b_up, self.b_down, self.b_del):
            b.setEnabled(editable)
        self.mk_state.setText("set by your organization" if self.cfg.mesh_key_managed() else
                              "set" if self.cfg.mesh_key() else "not set — required")

    def _add(self):
        d = TalkgroupEditDialog(self, None)
        if d.exec():
            self.cfg.save_user_talkgroup(d.result_tg)
            self._fill()
            self.on_change()

    def _edit(self):
        t = self._cur()
        if t is None:
            return
        d = TalkgroupEditDialog(self, t)
        if d.exec() and not t.managed:
            self.cfg.save_user_talkgroup(d.result_tg)
            self._fill()
            self.on_change()

    def _move(self, delta):
        t = self._cur()
        if t is None or t.managed:
            return
        self.cfg.move_user_talkgroup(t.key, delta)
        self._fill()
        self.on_change()

    def _delete(self):
        t = self._cur()
        if t is None or t.managed:
            return
        if QMessageBox.question(self, "Delete talkgroup", f"Delete {t.name}?") == QMessageBox.Yes:
            self.cfg.delete_user_talkgroup(t.key)
            self._fill()
            self.on_change()


class AlertButtonDialog(QDialog):
    """Add or change one quick-message button."""

    def __init__(self, parent, preset: A.Preset | None):
        super().__init__(parent)
        self.setWindowTitle("Edit quick message" if preset else "New quick message")
        self.setMinimumWidth(420)
        self.preset = preset
        form = QFormLayout(self)
        self.label = QLineEdit(preset.label if preset else "")
        self.label.setMaxLength(30)
        self.label.setPlaceholderText("e.g. Need backup")
        self.text = QPlainTextEdit(preset.text if preset else "")
        self.text.setPlaceholderText("The message sent to the other radios")
        self.text.setFixedHeight(72)
        form.addRow("Button label", self.label)
        form.addRow("Message sent", self.text)

        self.level = QComboBox()
        for k in (A.ALARM, A.NOTICE, A.TEXT):
            self.level.addItem({A.ALARM: "Alarm (siren on other radios)", A.NOTICE: "Notice (one chime)",
                                A.TEXT: "Text (silent)"}[k], k)
        lvl = preset.level if preset else A.NOTICE
        self.level.setCurrentIndex(self.level.findData(lvl))
        form.addRow("Type", self.level)

        tw = QWidget()
        tv = QVBoxLayout(tw)
        tv.setContentsMargins(0, 0, 0, 0)
        self.t_group = QButtonGroup(self)
        self.t_cur = QRadioButton("Talkgroup I'm on")
        self.t_all = QRadioButton("All my talkgroups")
        self.t_named = QRadioButton("A specific talkgroup:")
        self.t_name = QLineEdit()
        self.t_name.setPlaceholderText("Talkgroup name")
        for i, b in enumerate((self.t_cur, self.t_all, self.t_named)):
            self.t_group.addButton(b, i)
        tv.addWidget(self.t_cur)
        tv.addWidget(self.t_all)
        nr = QHBoxLayout()
        nr.addWidget(self.t_named)
        nr.addWidget(self.t_name, 1)
        tv.addLayout(nr)
        target = preset.target if preset else ""
        if target.lower() == A.TARGET_ALL:
            self.t_all.setChecked(True)
        elif target:
            self.t_named.setChecked(True)
            self.t_name.setText(target)
        else:
            self.t_cur.setChecked(True)
        self.t_group.idToggled.connect(lambda *_: self._targets())
        self._targets()
        form.addRow("Sends to", tw)

        self.confirm = QCheckBox("Ask before sending")
        self.confirm.setChecked(preset.confirm if preset else lvl == A.ALARM)
        self._confirm_touched = preset is not None
        self.confirm.clicked.connect(lambda: setattr(self, "_confirm_touched", True))
        self.level.currentIndexChanged.connect(self._level_changed)
        form.addRow("", self.confirm)

        bb = QDialogButtonBox(QDialogButtonBox.Save | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Save).setObjectName("primary")
        bb.accepted.connect(self._ok)
        bb.rejected.connect(self.reject)
        form.addRow(bb)

    def _targets(self):
        self.t_name.setEnabled(self.t_named.isChecked())

    def _level_changed(self):
        if not self._confirm_touched:  # alarms ask first unless the user chose otherwise
            self.confirm.setChecked(self.level.currentData() == A.ALARM)

    def _ok(self):
        text = self.text.toPlainText().strip() or self.label.text().strip()
        if not text:
            self.text.setFocus()
            QMessageBox.information(self, self.windowTitle(), "Enter the message to send.")
            return
        if self.t_named.isChecked():
            target = self.t_name.text().strip()
            if not target:
                self.t_name.setFocus()
                return
        elif self.t_all.isChecked():
            target = A.TARGET_ALL
        else:
            target = A.TARGET_CURRENT
        self.preset = A.Preset(self.label.text().strip() or text, " ".join(text.split()),
                               self.level.currentData(), target, self.confirm.isChecked())
        self.accept()


class AlertButtonsDialog(QDialog):
    """The quick-message buttons, editable when the policy doesn't set ``alert_buttons``.
    Changes are saved as they are made."""

    def __init__(self, parent, cfg, on_change, edit_index: int | None = None):
        super().__init__(parent)
        self.cfg, self.on_change = cfg, on_change
        self.presets = A.load_presets(cfg.policy, cfg.user_alert_buttons())
        self.setWindowTitle("Quick messages")
        self.resize(460, 440)
        v = QVBoxLayout(self)
        hint = QLabel("Double-click a message to change it. Use the arrows to reorder.")
        hint.setStyleSheet(f"color:{S.MUTED};")
        hint.setWordWrap(True)
        v.addWidget(hint)
        self.list = QListWidget()
        self.list.setStyleSheet(f"QListWidget::item{{padding:8px;border-radius:8px;}}"
                                f"QListWidget::item:selected{{background:{S.SURFACE_HIGH};}}")
        self.list.itemDoubleClicked.connect(lambda _: self._edit())
        self.list.currentRowChanged.connect(lambda *_: self._update())
        v.addWidget(self.list, 1)
        row = QHBoxLayout()
        self.b_add = QPushButton("Add")
        self.b_edit = QPushButton("Edit")
        self.b_del = QPushButton("Delete")
        self.b_up = QPushButton()
        self.b_up.setIcon(S.icon("up"))
        self.b_up.setToolTip("Move up")
        self.b_down = QPushButton()
        self.b_down.setIcon(S.icon("down"))
        self.b_down.setToolTip("Move down")
        for b in (self.b_add, self.b_edit, self.b_del, self.b_up, self.b_down):
            row.addWidget(b)
        row.addStretch(1)
        self.b_reset = QPushButton("Reset")
        self.b_reset.setToolTip("Go back to the built-in messages")
        row.addWidget(self.b_reset)
        v.addLayout(row)
        bb = QDialogButtonBox(QDialogButtonBox.Close)
        bb.button(QDialogButtonBox.Close).setText("Done")
        bb.rejected.connect(self.accept)
        v.addWidget(bb)
        self.b_add.clicked.connect(self._add)
        self.b_edit.clicked.connect(self._edit)
        self.b_del.clicked.connect(self._delete)
        self.b_up.clicked.connect(lambda: self._move(-1))
        self.b_down.clicked.connect(lambda: self._move(1))
        self.b_reset.clicked.connect(self._reset)
        self._fill(0)
        if edit_index is not None and 0 <= edit_index < len(self.presets):
            self.list.setCurrentRow(edit_index)

    def _fill(self, select: int = -1):
        self.list.clear()
        for p in self.presets:
            to = ""
            if p.target:
                to = "  → " + ("all talkgroups" if p.target.lower() == A.TARGET_ALL else p.target)
            it = QListWidgetItem(S.icon({A.ALARM: "alert", A.NOTICE: "campaign", A.TEXT: "chat"}[p.level],
                                        LEVEL_COLORS[p.level]),
                                 f"{p.label}\n{LEVEL_NAMES[p.level]}{to} · {p.text}")
            self.list.addItem(it)
        if self.list.count():
            self.list.setCurrentRow(max(0, min(select, self.list.count() - 1)))
        self._update()

    def _update(self):
        i = self.list.currentRow()
        has = 0 <= i < len(self.presets)
        self.b_edit.setEnabled(has)
        self.b_del.setEnabled(has)
        self.b_up.setEnabled(has and i > 0)
        self.b_down.setEnabled(has and i < len(self.presets) - 1)

    def _save(self, select: int):
        self.cfg.set_user_alert_buttons(A.presets_to_json(self.presets))
        self._fill(select)
        self.on_change()

    def _add(self):
        d = AlertButtonDialog(self, None)
        if d.exec():
            self.presets.append(d.preset)
            self._save(len(self.presets) - 1)

    def edit_row(self, i: int):
        if not 0 <= i < len(self.presets):
            return
        d = AlertButtonDialog(self, self.presets[i])
        if d.exec():
            self.presets[i] = d.preset
            self._save(i)

    def _edit(self):
        self.edit_row(self.list.currentRow())

    def _delete(self):
        i = self.list.currentRow()
        if 0 <= i < len(self.presets) and QMessageBox.question(
                self, "Quick messages", f"Delete \"{self.presets[i].label}\"?") == QMessageBox.Yes:
            del self.presets[i]
            self._save(i)

    def _move(self, delta: int):
        i = self.list.currentRow()
        j = i + delta
        if 0 <= i < len(self.presets) and 0 <= j < len(self.presets):
            self.presets[i], self.presets[j] = self.presets[j], self.presets[i]
            self._save(j)

    def _reset(self):
        if QMessageBox.question(self, "Quick messages",
                                "Replace your quick messages with the built-in ones?") == QMessageBox.Yes:
            self.cfg.set_user_alert_buttons(None)
            self.presets = A.load_presets(self.cfg.policy, None)
            self._fill(0)
            self.on_change()
