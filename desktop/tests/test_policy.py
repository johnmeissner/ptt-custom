"""Admin policy (desktop equivalent of the Android MDM managed configuration)."""
import json
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
home = tempfile.mkdtemp()
os.environ["MESH_PTT_HOME"] = home
os.environ["MESH_PTT_POLICY"] = os.path.join(home, "policy.json")

from mesh_ptt import alerts as A  # noqa: E402
from mesh_ptt.config import Config, Server, TalkgroupEntry  # noqa: E402

with open(os.environ["MESH_PTT_POLICY"], "w") as f:
    json.dump({
        "mesh_key": "a long shared mesh passphrase",
        "managed_talkgroups": [{"name": "Local", "key": "local talkgroup passphrase", "default": True},
                               {"name": "All Call", "key": "all call passphrase"},
                               {"name": "", "key": "skipped: no name"}],
        "allow_user_talkgroups": False,
        "managed_servers": [{"url": "ptt1.radiomesh.me", "server_name": "PTT 1", "token": "t"},
                            {"url": "https://ptt2.radiomesh.me:8443/"}],
        "allow_user_servers": False,
        "defaultUsername": "Dispatch Desk",
        "tx_tones": "false",
        "alert_duration": "10",
        "mesh_peers": "10.0.0.5:7480; site2.example.com",
        "scan_all_talkgroups": 1,
        "alert_buttons": [{"label": "Structure fire", "level": "alarm", "target": "All Call"},
                          {"label": "On scene", "level": "text"}],
    }, f)

cfg = Config()
fails = 0


def check(ok, what):
    global fails
    print(("PASS: " if ok else "FAIL: ") + what)
    fails += 0 if ok else 1


check(cfg.mesh_key_managed() and cfg.mesh_key() == "a long shared mesh passphrase", "managed mesh key")
cfg.set_mesh_key("user tries to change it")
check(cfg.mesh_key() == "a long shared mesh passphrase", "policy mesh key wins")
tgs = cfg.talkgroups()
check([(t.name, t.default, t.managed) for t in tgs] == [("Local", True, True), ("All Call", False, True)],
      f"managed talkgroups: {tgs}")
cfg.save_user_talkgroup(TalkgroupEntry("", "Mine", "my own talkgroup key"))
check(len(cfg.talkgroups()) == 2, "user talkgroups hidden when not allowed")
srv = cfg.servers()
check([s.url for s in srv] == ["https://ptt1.radiomesh.me:8443", "https://ptt2.radiomesh.me:8443"], f"server urls: {srv}")
check(srv[0].display_name == "PTT 1" and srv[0].token == "t" and all(s.managed for s in srv), "server fields")
check(cfg.static_peers() == [("10.0.0.5", 7480), ("site2.example.com", 7480)], f"peers: {cfg.static_peers()}")
check(cfg.get("scan_all_talkgroups") is True, "bool from int")
check(cfg.username == "Dispatch Desk" and cfg.is_locked("defaultUsername"), "username set and locked")
check(cfg.get("tx_tones") is False and cfg.get("alert_duration") == 10, "typed values from strings")
cfg.set("tx_tones", True)
check(cfg.get("tx_tones") is False, "locked setting can't be changed")
check(cfg.get("rx_tones") is True and not cfg.is_locked("rx_tones"), "unmanaged setting keeps default")
p = A.load_presets(cfg.policy)
check([(x.label, x.level, x.target, x.confirm) for x in p] ==
      [("Structure fire", "alarm", "All Call", True), ("On scene", "text", "", False)], "alert buttons")

# Without a policy: user mesh key, talkgroups and servers
os.remove(os.environ["MESH_PTT_POLICY"])
cfg.reload_policy()
check(not cfg.mesh_key_managed() and cfg.mesh_key() == "user tries to change it", "user mesh key")
check([t.name for t in cfg.talkgroups()] == ["Mine"], "user talkgroups when unmanaged")
a = cfg.save_user_talkgroup(TalkgroupEntry("", "Second", "second talkgroup key", default=True))
cfg.move_user_talkgroup(a.key, -1)
check([t.name for t in Config().talkgroups()] == ["Second", "Mine"], "reorder + persisted")
s = cfg.save_user_server(Server("", "ptt.example.com", "Home"))
check(Config().servers()[0].url == "https://ptt.example.com:8443", "user server saved")
cfg.delete_user_server(s.key)
check(Config().servers() == [], "user server deleted")
cfg.add_learned_servers(["https://a", "https://b"])
cfg.add_learned_servers(["https://b"])
check(Config().learned_servers() == ["https://a", "https://b"], "learned servers kept once")
msg = A.encode(A.ALARM, " Help ", "abcd1234")
d = A.decode(msg, "Unit 7")
check((d.level, d.text, d.sender, d.msg_id) == ("alarm", "Help", "Unit 7", "abcd1234"), "message format")
check(A.decode(b"plain", "x").level == "text", "non-JSON becomes text")
g = A.decode(b'{"v":1,"level":"text","text":"Queued","id":"ab12cd34","kind":"radio_tx","status":"queued"}', "GW")
check(g.kind == "radio_tx" and g.status == "queued" and g.quiet_radio_status, "radio gateway queued: quiet status")
g = A.decode(b'{"v":1,"level":"notice","text":"Not sent","id":"ab12cd35","kind":"radio_tx","status":"failed"}', "GW")
check(g.level == "notice" and not g.quiet_radio_status, "radio gateway failed: a notice")
check(not A.decode(msg, "Unit 7").quiet_radio_status, "ordinary message isn't a radio status")
print(f"failures: {fails}")
sys.exit(1 if fails else 0)
