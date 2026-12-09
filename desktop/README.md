# Mesh PTT for Windows

The desktop version of the Mesh PTT radio, interoperable with the Android apps: talkgroup list,
talker display (current and last talker), big PTT button, Radio / Peers / Alerts tabs, private
calls and messages, preset and custom alarms and notices.

* **Same mesh as Android**: a Python port of the app's mesh core (`mesh_ptt/mesh/`) with the same
  wire format and encryption (PROTOCOL.md). CI tests it against the Java core and the
  coordination server: group voice, private calls and messages, over a server, over direct UDP
  and across federated servers.
* **Keys**: header button 🔑 → *Talkgroups & keys*: set the mesh key and add talkgroups (name +
  key), with Generate / Copy. Or push them by policy.
* **Talk**: hold the on-screen button, hold **Space** in the window, a global hold-to-talk key
  (works in the background, e.g. F8 or a mouse side button), or a Bluetooth LE speaker mic (BTECH
  BS-22, Inrico, PTT-Z01).
* **Peers tab**: who is in the talkgroup and online; **Call** starts a private call (PTT goes to
  them until the call goes quiet or you click *End private call*), **Message** sends a private
  message (kept by the server if they're offline).
* **Runs in the tray**: closing the window keeps the radio on; the tray icon turns red while you
  transmit and green while receiving.
* **Policy**: an administrator can push the mesh key, talkgroups, servers, alert buttons and
  settings with `%ProgramData%\Mesh PTT\policy.json` or the registry
  (`HKLM\SOFTWARE\Policies\Radiomesh\MeshPTT`) — same keys as the Android MDM configuration. See
  [../MDM.md](../MDM.md#windows).

## Run from source

```
cd desktop
pip install -r requirements.txt      # Python 3.12; Windows also needs opus.dll next to the program
python -m mesh_ptt
```

## Tests

```
python tests/test_policy.py
PTT_COORD_SERVER=… MESH_JAVA_CP=../mesh/build/classes/java/main:../mesh/build/classes/java/test python tests/test_interop.py
QT_QPA_PLATFORM=offscreen PTT_COORD_SERVER=… MESH_JAVA_CP=… python tests/e2e_ui.py shots
```

`e2e_ui.py` runs the real window (offscreen) against a coordination server and an Android peer
(the Java core), transmits, receives, raises and receives alarms, makes a private call and sends a
private message, and saves screenshots of each state.

## Build (CI does this)

`packaging/`: PyInstaller spec, icon and version scripts, Inno Setup installer (adds a Windows
Firewall rule for the mesh's UDP port on all-users installs).
