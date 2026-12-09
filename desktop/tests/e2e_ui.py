"""End-to-end test of the Windows app's UI and radio against a coordination server and an Android
peer (the Java mesh core), with screenshots of each state for review.

    QT_QPA_PLATFORM=offscreen PTT_COORD_SERVER=… MESH_JAVA_CP=… python desktop/tests/e2e_ui.py out_dir
"""
import os
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
os.environ["MESH_PTT_HOME"] = tempfile.mkdtemp(prefix="ptt-e2e-")
os.environ["MESH_PTT_POLICY"] = os.path.join(os.environ["MESH_PTT_HOME"], "policy.json")

from PySide6.QtWidgets import QApplication  # noqa: E402

import test_interop as T  # noqa: E402
from mesh_ptt import alerts as A  # noqa: E402
from mesh_ptt.app import AppController  # noqa: E402
from mesh_ptt.config import Config, Server, TalkgroupEntry  # noqa: E402
from mesh_ptt.ui import style as S  # noqa: E402

OUT = sys.argv[1] if len(sys.argv) > 1 else "shots"
os.makedirs(OUT, exist_ok=True)
app = QApplication(sys.argv)
app.setStyleSheet(S.stylesheet())
fails = 0


def check(ok, what):
    global fails
    print(("PASS: " if ok else "FAIL: ") + what, flush=True)
    fails += 0 if ok else 1


def pump(seconds):
    end = time.time() + seconds
    while time.time() < end:
        app.processEvents()
        time.sleep(0.02)


def until(cond, seconds):
    end = time.time() + seconds
    while time.time() < end:
        pump(0.1)
        if cond():
            return True
    return False


def shot(ctl, name):
    pump(0.4)
    ctl.window.grab().save(os.path.join(OUT, name + ".png"))


try:
    url = T.start_server("e2e")
    android = T.JavaPeer("Android", 0, url, tgs=[("Local", T.LOCAL_KEY), ("Radio", T.RADIO_KEY)])
except T.Skip as e:
    print("SKIP:", e)
    sys.exit(0)

cfg0 = Config()
cfg0.set("defaultUsername", "Desk 1")
cfg0.set("ptt_hotkey", "")
cfg0.state["name_confirmed"] = True
cfg0.save_state()
cfg0.set_mesh_key(T.MESH)
cfg0.save_user_talkgroup(TalkgroupEntry("", "Local", T.LOCAL_KEY, default=True))
cfg0.save_user_talkgroup(TalkgroupEntry("", "Radio", T.RADIO_KEY))
cfg0.save_user_talkgroup(TalkgroupEntry("", "Nobody here", "a talkgroup key nobody else has"))
cfg0.save_user_server(Server("", url, "CI server"))

ctl = AppController(app, interactive=False)
ctl.audio.test_tone = True  # no microphone on CI: transmit a tone
ctl.window.resize(430, 820)
ctl.window.show()
pump(0.5)
shot(ctl, "0-off")
ctl.power_on()
check(until(lambda: ctl.radio.snapshot().state == "online", 15), "radio online via the server")
check(until(lambda: any(p.name == "Android" and p.online for p in ctl.radio.snapshot().peers), 10),
      "sees the Android peer")
s = ctl.radio.snapshot()
check([t.name for t in s.talkgroups] == ["Local", "Radio", "Nobody here"] and s.current.name == "Local",
      "talkgroups listed, default selected")
check(until(lambda: next(t for t in ctl.radio.snapshot().talkgroups if t.name == "Local").online == 1, 5),
      "talkgroup shows 1 online member")
shot(ctl, "1-online")

# Windows -> Android: PTT on the Local talkgroup
ctl.radio.ptt_down()
pump(1.0)
check(ctl.radio.snapshot().talking_self, "transmitting")
shot(ctl, "2-transmitting")
ctl.radio.ptt_up()
check(T.expect(android.events, "RX Local Desk 1", 5) is not None, "Android hears the PC on Local")

# Android -> Windows
android.cmd("talk Local a,b,c,d,e,f,g,h,i,j,k,l,m,n")
check(until(lambda: ctl.radio.snapshot().talker == "Android", 5), "PC shows Android talking")
shot(ctl, "3-receiving")
check(until(lambda: ctl.radio.snapshot().last_talker == "Android", 5), "last talker shown")
shot(ctl, "4-last-talker")

# Android raises an alarm on Local
android.cmd("msg Local " + A.encode(A.ALARM, "Structure fire at the depot", "e2e00001").decode())
check(until(lambda: (ctl.radio.snapshot().alert or A.Entry("", "", "", None, 0)).text == "Structure fire at the depot",
            5), "alarm banner from Android")
shot(ctl, "5-alarm")
ctl.radio.dismiss_alert()

# PC sends a notice to all talkgroups; Android gets it on both its talkgroups
r = ctl.radio.send_alert("All units return to base", A.NOTICE, A.TARGET_ALL)
check(r == "sent", f"send to all talkgroups: {r}")
check(T.expect(android.events, "MSG Local Desk 1", 5) is not None, "Android got the notice")
ctl.window.tabs.setCurrentIndex(2)
shot(ctl, "6-alerts-tab")

# Peers tab, private call and private message
ctl.window.tabs.setCurrentIndex(1)
pump(0.6)
shot(ctl, "7-peers")
peer = next(p for p in ctl.radio.peers() if p.name == "Android")
ctl.radio.start_private(peer)
ctl.window.tabs.setCurrentIndex(0)
ctl.radio.ptt_down()
pump(0.6)
shot(ctl, "8-private-call")
ctl.radio.ptt_up()
check(T.expect(android.events, "RX private Desk 1", 5) is not None, "private call reaches Android")
check(ctl.radio.send_private(peer, "see you at the depot") == "sent", "private message sealed")
check(T.expect(android.events, "MSG private Desk 1", 5) is not None, "private message reaches Android")
ctl.radio.end_private()

# Selecting another talkgroup; then turning the radio off
nobody = next(t for t in ctl.radio.snapshot().talkgroups if t.name == "Nobody here")
ctl.radio.select_talkgroup(nobody)
pump(0.3)
check(ctl.radio.snapshot().current.name == "Nobody here", "talkgroup switch")
ctl.window.resize(900, 560)
ctl.window.tabs.setCurrentIndex(0)
shot(ctl, "9-wide")
from mesh_ptt.ui.dialogs import SettingsDialog, TalkgroupsDialog, ServersDialog  # noqa: E402

for name, d in (("10-settings", SettingsDialog(ctl.window, ctl.cfg, ctl)),
                ("11-talkgroups", TalkgroupsDialog(ctl.window, ctl.cfg, lambda: None)),
                ("12-servers", ServersDialog(ctl.window, ctl.cfg, lambda: None))):
    d.show()
    pump(0.4)
    d.grab().save(os.path.join(OUT, name + ".png"))
    d.close()
# The coordination server goes away: the radio stays usable (local mesh), with the reason shown.
T.PROCS[0].kill()
check(until(lambda: bool(ctl.radio.snapshot().server_status), 10), "server problem shown")
s = ctl.radio.snapshot()
check(s.state == "online" and ctl.window.ptt.isEnabled(), f"still online, PTT enabled: {s.state}")
check(until(lambda: ctl.window.lcd_server.isVisible() and "unreachable" in ctl.window.lcd_server.text(), 3),
      "status line in the display")
ctl.window.resize(430, 820)
shot(ctl, "13-server-down")
ctl.radio.disconnect()
check(until(lambda: ctl.radio.snapshot().state == "offline", 3), "radio off")
ctl.quit()
android.cmd("quit")
for p in T.PROCS:
    p.kill()
print(f"failures: {fails}")
os._exit(1 if fails else 0)
