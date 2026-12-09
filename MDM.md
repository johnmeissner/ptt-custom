# Managed configuration (MDM / Android Enterprise, Windows policy)

Mesh PTT comes as two Android apps that install side by side (and next to the
Mumble-based Radiomesh PTT), each with its own managed configuration, and a
Windows app that reads the same keys from a policy file or the registry (see
*Windows* at the end):

| App | ID / install | Name |
|---|---|---|
| Android | `me.radiomesh.meshptt.mdm` | Mesh PTT (Managed) |
| Android | `me.radiomesh.meshptt.user` | Mesh PTT (User) |
| Windows | `MeshPTT-Setup-<version>.exe` or portable zip | Mesh PTT |

They're configured through Android
[managed configurations](https://developer.android.com/work/managed-configurations).
The schema ships in the app (`res/xml/app_restrictions.xml`), so consoles such
as Google AMAPI, Intune, Workspace ONE or Headwind MDM render a form for it.
Settings keys are the same as Radiomesh PTT where the setting still exists.

## Mesh

| Key | Type | Default | Meaning |
|---|---|---|---|
| `mesh_key` | string | – | The mesh key: a passphrase, 64 hex digits or base64 of 32 bytes. Phones with the same key form one mesh. When set, users can't see or change it. |
| `managed_talkgroups` | bundle_array | – | Talkgroups (below). Shown with a lock; users can't edit them. |
| `allow_user_talkgroups` | bool | `true` | `false`: only managed talkgroups. |
| `managed_servers` | bundle_array | – | Coordination servers (below). |
| `allow_user_servers` | bool | `true` | `false`: only managed servers (plus learned ones, see `use_learned_servers`). |
| `lan_discovery` | bool | `true` | Find phones on the same network by encrypted UDP broadcast, and talk to them directly. |
| `mesh_relay` | bool | `true` | Relay for phones that can't reach a server, and between LAN segments. |
| `direct_private_calls` | bool | `true` | Set up direct (hole-punched) paths for private calls. |
| `use_learned_servers` | bool | `true` | Also use servers that the coordination servers are federated with. |
| `mesh_peers` | string | – | Fixed peers to link with directly, `host:port` separated by `;` (e.g. sites over NetBird/VPN). |
| `mesh_udp_port` | integer | `7480` | UDP port for LAN/direct links. |
| `prekey_retention_hours` | integer | `24` | How long old prekeys are kept (1–168). Messages stored for an offline phone longer than this can't be read; shorter = stronger forward secrecy. |
| `scan_all_talkgroups` | bool | `false` | Hear every talkgroup, not just the selected one (more data and battery). |
| `private_call_hang` | integer | `30` | Seconds of silence after which a private call ends and PTT returns to the talkgroup. |

Each `managed_talkgroups` entry:

| Key | Type | Meaning |
|---|---|---|
| `name` | string | **Required.** Display name. |
| `key` | string | **Required.** Talkgroup key (passphrase, 64 hex or base64). Phones with the same key are in the same talkgroup, whatever its name. |
| `default` | bool | Selected the first time the radio starts. |

Each `managed_servers` entry:

| Key | Type | Meaning |
|---|---|---|
| `url` | string | **Required.** e.g. `https://ptt1.example.com:8443`. Without a port, 8443 is used. |
| `server_name` | string | Display name. |
| `token` | string | Access token, if the server sets `ACCESS_TOKEN`. |
| `pin_sha256` | string | SHA-256 of the server's certificate, only for servers without a CA-signed certificate. |

The app probes all servers and connects to the one with the lowest latency,
failing over to the next. Policy changes apply immediately (a new mesh key
restarts the radio).

## Settings

Only keys present in the policy are applied. With `lock_managed_settings`
(default `true`) they're greyed out in Settings.

| Key | Type | Default | Meaning |
|---|---|---|---|
| `lock_managed_settings` | bool | `true` | Grey out settings set by policy. |
| `hide_settings` | bool | `false` | Remove the Settings button. |
| `defaultUsername` | string | `Radio-NNNN` | Name others see. Empty = user chooses. |
| `auto_connect_last` | bool | `true` | Turn the radio on when the app opens. |
| `stay_awake` | bool | `false` | Keep the screen on while the radio is on. |
| `start_on_boot` | bool | `false` | Open the app after boot / app update (see below). |
| `togglePtt` | bool | `false` | Press to start, press again to stop. |
| `talkKey` | integer | `-1` | Hardware PTT [keycode](https://developer.android.com/reference/android/view/KeyEvent) (e.g. Samsung XCover key `1015`), `-1` = none. |
| `tx_tones` | bool | `true` | Talk-permit / end-of-transmission tones. |
| `rx_tones` | bool | `true` | Tones when someone starts and finishes talking. |
| `ptt_vibrate` | bool | `true` | Haptic feedback on the on-screen PTT button. |
| `tx_timeout` | integer | `0` | Maximum transmission length in seconds, `0` = none. |
| `half_duplex` | bool | `false` | Mute playback while transmitting. |
| `input_bitrate` | integer | `16000` | Opus bitrate, 6000–64000 (16 kHz voice). |
| `audio_per_packet` | choice | `2` | `1`, `2`, `3` = 20/40/60 ms of audio per packet (more = fewer packets, a little more latency). |
| `preprocessor_enabled` | bool | `true` | Noise suppression. |
| `inputVolume` | integer | `100` | Microphone volume %, 0–200. |
| `outputVolume` | integer | `100` | Speaker volume %, 0–200. |

### Alerts and messages

The **Alerts** tab (next to **Radio**) has preset message buttons, a custom
message box and the recent message history. The red button on the Radio tab
(hold it) sends the emergency alarm without opening the tab. Every message has
a type:

| Type | On the other phones |
|---|---|
| `alarm` | Siren on the alarm volume (sounds in silent/vibrate mode), vibration, a flashing red banner that stays until dismissed, a high-priority notification, and the screen wakes. |
| `notice` | One chime, a short buzz, an amber banner and a notification. |
| `text` | Silent: only listed in the history (the Alerts tab shows an unread count). |

Messages are encrypted end to end like voice (see PROTOCOL.md), for every phone
that has the talkgroup's key. Private messages (Peers tab) to a phone that is
offline are kept by the coordination server and delivered when it comes back.
Each phone can send one alarm every 5 seconds.

**Preset buttons — `alert_buttons`** (bundle array). If the policy sets it,
even to an empty list, it replaces the built-in buttons (Emergency, Need
backup, Return to base, All clear) and users can't change them. If it isn't
set, users can edit the buttons themselves (Alerts tab → **Edit**, long-press
on Android, right-click on Windows); setting it later overrides their edits.

| Key | Type | Meaning |
|---|---|---|
| `label` | string | Button text. Defaults to `text`. |
| `text` | string | Message sent. Defaults to `label`. |
| `level` | choice | `alarm`, `notice` (default) or `text`. |
| `target` | string | Empty = the talkgroup the user is on; `all` = every talkgroup on the phone; or a talkgroup name, e.g. `All Call`. |
| `confirm` | bool | Ask before sending. Default: on for alarms, off otherwise. |

Custom messages always go to the talkgroup the user is on.

| Key | Type | Default | Meaning |
|---|---|---|---|
| `alerts_tab` | bool | `true` | Show the Alerts tab. Incoming messages still sound and show a banner without it. |
| `alert_free_text` | bool | `true` | Show the custom message box. |
| `alert_free_text_level` | choice | `choose` | `choose` (user picks Alarm / Notice / Text), or always `alarm`, `notice` or `text`. |
| `alert_enabled` | bool | `true` | Show the hold-to-alert button on the Radio tab. |
| `alert_sound` | bool | `true` | Play the alarm/chime for incoming alerts and notices. |
| `alert_vibrate` | bool | `true` | Vibrate for incoming alerts and notices. |
| `emergency_key_hold` | integer | `2` | Hold the emergency key this many seconds to send an emergency alarm (0 = off). A shorter press does nothing. |
| `emergency_key` | integer | `1079` | Key code of the emergency key: Samsung XCover Top key by default, `-1` = none. Ignored if it is also the `talkKey`. |
| `emergency_key_text` | string | *(empty)* | Message the emergency key sends; empty = "Emergency — need immediate assistance". |
| `emergency_key_target` | choice | `current` | `current` (talkgroup the user is on) or `all` (every talkgroup). |
| `alert_duration` | integer | `10` | Alarm length in seconds (1–120). The banner stays until dismissed. |

### Bluetooth speaker mics and PTT buttons

Ported from the Radio app; same keys and the same device support.

| Key | Type | Default | Meaning |
|---|---|---|---|
| `ble_ptt_enabled` | bool | `false` | Use a Zello-compatible speaker mic / PTT button. |
| `ble_ptt_device_name` | string | `BS-22;B01;B02PTT;PTT-` | Device-name substrings to connect to. |
| `ble_ptt_characteristic` | string | – | Learned PTT characteristic UUID. Empty = built-in profiles. |
| `ble_ptt_press_value` | string | – | Learned hex value on press (trailing `*` = prefix match). |
| `ble_ptt_release_value` | string | – | Learned hex value on release. Empty = each press toggles. |
| `bt_auto_sco` | bool | `false` | Route audio through the paired speaker mic (pair it with *Phone calls* on). |
| `bt_sco_on_demand` | bool | `false` | With `bt_auto_sco`: open the headset link only while someone talks. |
| `bt_media_button_ptt` | bool | `false` | Headset play/pause/call button is PTT, also with the screen off. |
| `bt_media_button_mode` | choice | `toggle` | `toggle` or `hold`. |

Built-in profiles (no learning needed):

| Path | Protocol | Devices |
|---|---|---|
| BLE GAIA char `00001102-d102-11e1-9b23-00025b00a5a5` | `100a01011010` down / `100a01011011` up | **BTECH BS-22** |
| BLE char `894c8042-e841-461c-a5c9-5a73d25db08e` | `01` / `00` | Inrico B02/BT02 |
| BLE char `FFE1` | `01` / `00` | PTT-Z01, Pryme BT-PTT-Z, HM-10 style |
| BLE or classic SPP | ASCII `+PTT=P` / `+PTT=R` | Inrico |
| HFP vendor event | `+XEVENT: TALK,1` / `TALK,0` | Inrico |

BLE devices need no pairing (Android 12+ asks for *Nearby devices*). For the
mic's speaker and microphone, pair it in Android Bluetooth settings with *Phone
calls* allowed and turn on `bt_auto_sco`. Device-owner MDMs can pre-grant
`RECORD_AUDIO`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN` and `POST_NOTIFICATIONS`.

## Battery

Idle, the app keeps one WebSocket to a coordination server and nothing else:
no wake lock, no audio hardware, no timers of its own. The server pings it
(every `PING_INTERVAL`, 240 s by default) and the phone wakes just long enough
to answer. Exempting the app from battery optimization (Settings → *Receive
while asleep*, or by MDM policy) is recommended so Android doesn't restrict it.

## Starting at boot

With `start_on_boot` and `auto_connect_last`, a phone comes back on the air
after a reboot or an MDM-pushed update without anyone touching it. Android 10+
only lets an app open itself from the background if it has **Display over
other apps** (`SYSTEM_ALERT_WINDOW`, grantable by most device-owner MDMs, or
use the MDM's kiosk/"launch on boot"). Without it a "tap to start"
notification is shown.

## Example (AMAPI managed configuration JSON)

```json
{
  "mesh_key": "base64:3q2+7w8Jp1x...generated...=",
  "managed_talkgroups": [
    { "name": "Local", "key": "f0e1...64 hex digits...", "default": true },
    { "name": "Radio", "key": "a long shared passphrase for radio" },
    { "name": "All Call", "key": "another long shared passphrase" }
  ],
  "allow_user_talkgroups": false,
  "managed_servers": [
    { "server_name": "PTT 1", "url": "https://ptt1.radiomesh.me" },
    { "server_name": "PTT 2", "url": "https://ptt2.radiomesh.me" }
  ],
  "allow_user_servers": false,
  "start_on_boot": true,
  "ble_ptt_enabled": true,
  "bt_auto_sco": true,
  "alert_buttons": [
    { "label": "Emergency", "text": "Emergency - need immediate assistance", "level": "alarm" },
    { "label": "Return to base", "level": "notice", "target": "all" }
  ]
}
```

Generate keys in the app (Mesh key / Talkgroups → **Generate** → **Copy**) or
with `openssl rand -base64 32`.

## Testing without an MDM

Install Google's [Test DPC](https://github.com/googlesamples/android-testdpc),
make it device or profile owner, then *Manage app restrictions* →
`me.radiomesh.meshptt.mdm`.

## Samsung XCover key

The XCover (side PTT) key reports key code **1015**. Setting `talkKey` to 1015
makes it work while the app is on screen. To use it with the screen off or the
app in the background, map the key to the app:

- **On the phone:** Settings → Advanced features → XCover key → turn on
  *Control XCover key with app* and pick **Mesh PTT (Managed)** / **Mesh PTT (User)**.
  The app then receives Samsung's `HARD_KEY_REPORT` broadcast for the key
  (1015 always means PTT).
- **Top key = emergency:** also map the **Top key** to the app the same way.
  Holding it for 2 s (`emergency_key_hold`) sends an emergency alarm (siren on
  the other radios), with the screen off too; the phone vibrates/chimes to
  confirm, or plays the "denied" tone if it couldn't send (offline, or another
  alarm in the last 5 s). Set `talkKey` to 1079 instead to make it a PTT key.
- **With Knox Service Plugin (managed key mapping):** set the package name to
  `me.radiomesh.meshptt.mdm`, *Use Samsung Intent* = true, or custom intents
  `me.radiomesh.ptt.action.PTT_PRESS` / `me.radiomesh.ptt.action.PTT_RELEASE`.

## Windows

The Windows app reads the same keys (where they apply to a PC) from:

* `%ProgramData%\Mesh PTT\policy.json` — one JSON object, e.g. the AMAPI example above
  (deploy with Intune, GPO, SCCM, …), and/or
* the registry `HKLM\SOFTWARE\Policies\Radiomesh\MeshPTT`: one value per key (REG_SZ /
  REG_DWORD; lists as a JSON string), or a REG_SZ value `Policy` holding the whole JSON
  document. Registry values win.

The policy is re-read every 30 seconds. Desktop-only settings: `ptt_hotkey` (global
hold-to-talk key, e.g. `f8`, `ctrl_r`, `pause`, `mouse_x1` / `mouse_x2` mouse buttons), `space_ptt`,
`input_device` / `output_device` (device names), `output_volume`, `minimize_to_tray`. Android-only
keys (Samsung keys, Bluetooth headset audio routing) are ignored.

Silent install: `MeshPTT-Setup-<version>.exe /VERYSILENT /ALLUSERS` (an all-users install also
adds a Windows Firewall rule so other radios on the LAN can reach the PC directly).
