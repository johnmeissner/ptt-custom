"""Application wiring: window, tray icon, global PTT key, Bluetooth PTT, policy updates."""
from __future__ import annotations

import os
import sys

from PySide6.QtCore import QTimer
from PySide6.QtGui import QAction
from PySide6.QtNetwork import QLocalServer, QLocalSocket
from PySide6.QtWidgets import QApplication, QInputDialog, QMenu, QMessageBox, QSystemTrayIcon

from . import APP_NAME, __version__
from .audio import AudioEngine
from .bleptt import BlePtt
from .client import OFFLINE, ONLINE, RadioClient
from .config import Config
from .hotkey import KEY_CHOICES, GlobalPtt
from .ui import style as S
from .ui.dialogs import MeshKeyDialog, ServersDialog, SettingsDialog, TalkgroupsDialog
from .ui.main_window import MainWindow

INSTANCE_KEY = "mesh-ptt-" + (os.environ.get("USERNAME") or os.environ.get("USER") or "user")


def set_start_with_windows(on: bool):
    if sys.platform != "win32":
        return
    import winreg

    key = r"Software\Microsoft\Windows\CurrentVersion\Run"
    exe = sys.executable if getattr(sys, "frozen", False) else f'"{sys.executable}" -m mesh_ptt'
    cmd = f'"{exe}" --minimized' if getattr(sys, "frozen", False) else f"{exe} --minimized"
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, key, 0, winreg.KEY_SET_VALUE) as k:
            if on:
                winreg.SetValueEx(k, APP_NAME, 0, winreg.REG_SZ, cmd)
            else:
                try:
                    winreg.DeleteValue(k, APP_NAME)
                except FileNotFoundError:
                    pass
    except OSError as e:
        print("[app] can't update startup entry:", e)


class AppController:
    def __init__(self, app: QApplication, minimized=False, interactive=True):
        self.app = app
        self.interactive = interactive
        self.cfg = Config()
        self.audio = AudioEngine()
        self._apply_audio()
        self.radio = RadioClient(self.cfg, self.audio)
        self.hotkey = GlobalPtt(self.radio.ptt_down, self.radio.ptt_up)
        self.hotkey.set_key(self.cfg.get("ptt_hotkey"))
        self.ble = BlePtt(self.radio.ptt_down, self.radio.ptt_up)
        if self.cfg.get("ble_ptt_enabled"):
            self.ble.start(self.cfg.get("ble_ptt_device_name"))
        set_start_with_windows(bool(self.cfg.get("start_on_boot")))
        self.window = MainWindow(self.cfg, self.radio, self.audio, self)
        self._tray_state = None
        self._make_tray()
        self.policy_timer = QTimer(interval=30000, timeout=self._check_policy)
        self.policy_timer.start()
        if not minimized:
            self.window.show()
        if interactive:
            QTimer.singleShot(300, self._startup)

    # ----------------------------------------------------------------- startup
    def _startup(self):
        if not self.cfg.managed and not self.cfg.state.get("name_confirmed"):
            name, ok = QInputDialog.getText(self.window, "Your name", "Shown to others when you talk:",
                                            text=self.cfg.username)
            if ok and name.strip():
                self.cfg.set("defaultUsername", name.strip())
            self.cfg.state["name_confirmed"] = True
            self.cfg.save_state()
        if not self.cfg.mesh_key() and self.window.isVisible():
            # First run: join or create a mesh, then add a talkgroup.
            MeshKeyDialog(self.window, self.cfg, lambda: None).exec()
            if self.cfg.mesh_key() and not self.cfg.talkgroups() and self.cfg.allow_user_talkgroups():
                TalkgroupsDialog(self.window, self.cfg, lambda: None).exec()
        if self.cfg.mesh_key() and (self.cfg.get("auto_connect_last") or self.cfg.state.get("radio_on")):
            self.radio.connect()

    def power_on(self):
        if not self.cfg.mesh_key():
            self.show_talkgroups()
            if not self.cfg.mesh_key():
                return
        self.radio.connect()

    def _apply_audio(self):
        self.audio.input_gain = int(self.cfg.get("inputVolume") or 100) / 100
        self.audio.output_gain = int(self.cfg.get("output_volume") or 100) / 100
        self.audio.start(self.cfg.get("input_device") or "", self.cfg.get("output_device") or "")

    # ----------------------------------------------------------------- UI hooks
    def show_window(self):
        self.window.showNormal()
        self.window.raise_()
        self.window.activateWindow()

    def show_servers(self):
        ServersDialog(self.window, self.cfg, self.radio.reload_config).exec()

    def show_talkgroups(self):
        TalkgroupsDialog(self.window, self.cfg, self.radio.reload_config).exec()

    def show_settings(self):
        SettingsDialog(self.window, self.cfg, self).exec()
        self.window.reload_config()

    def setting_changed(self, key):
        if key == "ptt_hotkey":
            self.hotkey.set_key(self.cfg.get("ptt_hotkey"))
        elif key in ("ble_ptt_enabled", "ble_ptt_device_name"):
            self.ble.stop()
            if self.cfg.get("ble_ptt_enabled"):
                self.ble.start(self.cfg.get("ble_ptt_device_name"))
        elif key in ("input_device", "output_device", "inputVolume", "output_volume"):
            if key in ("inputVolume", "output_volume"):
                self.audio.input_gain = int(self.cfg.get("inputVolume") or 100) / 100
                self.audio.output_gain = int(self.cfg.get("output_volume") or 100) / 100
            else:
                self._apply_audio()
        elif key == "start_on_boot":
            set_start_with_windows(bool(self.cfg.get("start_on_boot")))
        elif key in ("defaultUsername", "lan_discovery", "mesh_relay", "direct_private_calls", "use_learned_servers",
                     "mesh_peers", "mesh_udp_port", "prekey_retention_hours", "scan_all_talkgroups"):
            self.radio.reload_config()

    @staticmethod
    def hotkey_label(name):
        return dict(KEY_CHOICES).get(name, name.upper())

    def status_extra(self) -> str:
        parts = []
        if self.cfg.get("ble_ptt_enabled"):
            parts.append(f"Bluetooth PTT: {self.ble.status}")
        if self.hotkey.error:
            parts.append(self.hotkey.error)
        if self.audio.error and "PortAudio" not in self.audio.error:
            parts.append(f"Audio: {self.audio.error}")
        if self.cfg.managed:
            parts.append("Managed")
        return " · ".join(parts)

    def drain_events(self):
        while not self.radio.events.empty():
            kind, arg = self.radio.events.get_nowait()
            if kind == "message":
                self.window.toast(arg)
            elif kind == "alert":
                title = ("\U0001F6A8 ALERT" if arg.level == "alarm" else "\U0001F4E2 Notice") + f" from {arg.sender}"
                self.tray_message(title, arg.text or (arg.talkgroup or ""),
                                  QSystemTrayIcon.Critical if arg.level == "alarm" else QSystemTrayIcon.Information)
                if arg.level == "alarm":
                    self.show_window()
                QApplication.alert(self.window, 0 if arg.level == "alarm" else 3000)

    # ----------------------------------------------------------------- tray
    def _make_tray(self):
        self.tray = QSystemTrayIcon(S.app_icon(S.OFFLINE))
        self.tray.setToolTip(APP_NAME)
        menu = QMenu()
        a = QAction("Open", menu)
        a.triggered.connect(self.show_window)
        menu.addAction(a)
        self.act_conn = QAction("Turn radio off", menu)
        self.act_conn.triggered.connect(self.window._toggle_connection)
        menu.addAction(self.act_conn)
        menu.addSeparator()
        q = QAction("Quit", menu)
        q.triggered.connect(self.quit)
        menu.addAction(q)
        self.tray.setContextMenu(menu)
        self.tray.activated.connect(lambda r: self.show_window() if r in (
            QSystemTrayIcon.Trigger, QSystemTrayIcon.DoubleClick) else None)
        if QSystemTrayIcon.isSystemTrayAvailable():
            self.tray.show()

    def update_tray(self, snap, tx, rx):
        color = S.TX if tx else S.RX if rx else S.ACCENT if snap.state == ONLINE else S.OFFLINE
        if color != self._tray_state:
            self._tray_state = color
            self.tray.setIcon(S.app_icon(color))
        self.act_conn.setText("Turn radio on" if snap.state == OFFLINE else "Turn radio off")
        tg = snap.current.name if snap.current else ""
        self.tray.setToolTip(f"{APP_NAME} — {snap.via or snap.state}" + (f" · {tg}" if tg else ""))

    def tray_message(self, title, text, icon=QSystemTrayIcon.Information):
        if self.tray.isVisible():
            self.tray.showMessage(title, text, icon, 8000)

    # ----------------------------------------------------------------- policy
    def _check_policy(self):
        if not self.cfg.reload_policy():
            return
        self.window.reload_config()
        self.hotkey.set_key(self.cfg.get("ptt_hotkey"))
        set_start_with_windows(bool(self.cfg.get("start_on_boot")))
        if self.radio.snapshot_state() != OFFLINE:
            self.radio.reload_config()  # talkgroups, servers, mesh key (restarts if it changed)
        elif self.cfg.mesh_key() and self.cfg.get("auto_connect_last"):
            self.radio.connect()

    def quit(self):
        self.window._quitting = True
        self.hotkey.stop()
        self.ble.stop()
        self.radio.shutdown()
        self.audio.stop()
        self.tray.hide()
        self.app.quit()


def selftest() -> int:
    """Packaging check for CI: libraries load, Opus works, the window builds."""
    if sys.platform != "win32":
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
    import opuslib

    enc = opuslib.Encoder(48000, 1, "voip")
    pkt = enc.encode(b"\x00\x00" * 960, 960)
    dec = opuslib.Decoder(48000, 1).decode(pkt, 960)
    assert len(dec) == 1920, len(dec)
    import tempfile

    os.environ["MESH_PTT_HOME"] = tempfile.mkdtemp()
    # The mesh core's crypto (and the key stretching) must work in the frozen build.
    from .mesh import core as MC
    a, b = MC.Identity.create(), MC.Identity.create()
    tg = MC.Talkgroup.from_text("t", "selftest passphrase")
    env = MC.build_envelopes(a, MC.VOICE_KEY, MC.FLAG_GROUP, tg.tag, tg.key, b"12345678", b"k" * 32, b"x",
                             [MC.Recipient(b.node_id, *b.current_prekey())])
    assert MC.open_envelope(b, env[0], tg.key).payload == b"x"
    import threading

    dog = threading.Timer(60, lambda: os._exit(3))  # never hang a CI runner
    dog.daemon = True
    dog.start()
    app = QApplication(sys.argv)
    app.setStyleSheet(S.stylesheet())
    ctl = AppController(app, minimized=True, interactive=False)
    ctl.window.show()
    QTimer.singleShot(1500, ctl.quit)
    app.exec()
    msg = f"selftest ok: Mesh PTT {__version__}, mesh crypto ok, opus packet {len(pkt)} bytes, audio: {ctl.audio.error or 'ok'}"
    print(msg)
    out = os.environ.get("MESH_SELFTEST_OUT")
    if out:  # the windowed exe has no console
        with open(out, "w", encoding="utf-8") as f:
            f.write(msg + "\n")
    del ctl
    return 0


def main(argv=None) -> int:
    argv = list(sys.argv if argv is None else argv)
    if "--selftest" in argv:
        try:
            return selftest()
        except BaseException:
            import traceback

            out = os.environ.get("MESH_SELFTEST_OUT")
            if out:
                with open(out, "w", encoding="utf-8") as f:
                    f.write("selftest FAILED\n" + traceback.format_exc())
            raise
    if "--version" in argv:
        print(__version__)
        return 0
    app = QApplication(argv)
    app.setApplicationName(APP_NAME)
    app.setApplicationVersion(__version__)
    app.setQuitOnLastWindowClosed(False)
    app.setWindowIcon(S.app_icon())
    app.setStyleSheet(S.stylesheet())
    # single instance: a second start just shows the running window
    sock = QLocalSocket()
    sock.connectToServer(INSTANCE_KEY)
    if sock.waitForConnected(300):
        sock.write(b"show")
        sock.flush()
        sock.waitForBytesWritten(300)
        return 0
    QLocalServer.removeServer(INSTANCE_KEY)
    server = QLocalServer()
    server.listen(INSTANCE_KEY)
    ctl = AppController(app, minimized="--minimized" in argv)
    server.newConnection.connect(lambda: (server.nextPendingConnection(), ctl.show_window()))
    return app.exec()
