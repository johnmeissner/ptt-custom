# Mesh PTT

A push-to-talk radio app for Android that works **peer to peer**: phones with the same mesh key
talk to each other directly over an encrypted, self-healing mesh. No server is needed on a
local network. Optional [coordination servers](https://github.com/johnmeissner/ptt-coord-server)
connect phones across the internet and through NAT, and federate with each other.

Same radio screen, alerts and MDM approach as Radiomesh PTT (the Mumble-based app), with a new
transport underneath.

| App | App ID / file |
|---|---|
| **Mesh PTT (Managed)** — Android | `me.radiomesh.meshptt.mdm` |
| **Mesh PTT (User)** — Android | `me.radiomesh.meshptt.user` |
| **Mesh PTT for Windows** | installer or portable zip ([desktop/](desktop/)) |

The two Android apps install side by side (and next to Radiomesh PTT), each with its own MDM
managed configuration; Android 10 or newer. The Windows app has the same radio screen, Peers and
Alerts tabs and policy keys, and talks to the Android apps over the same encrypted mesh.

## Features

- **Talkgroups defined by keys**: a talkgroup is a name and a symmetric key. Phones with the same
  key hear each other. Keys are set in the app (Generate / Copy) or pushed by MDM.
- **Peers in talkgroups**: the Peers tab lists who is in the current talkgroup (or everyone),
  online or offline, and how each one is connected: "Local network (direct)", "Direct over the
  internet", "Direct (fixed address)", "Through server PTT 1" (same server), "Through server
  PTT 1 → ptt2" (on another, federated server), or "Relayed by <phone>".
- **Private calls and messages**: tap a peer to talk privately (PTT goes to them until the call
  goes quiet) or send a message. Messages to offline phones are kept by the server and
  delivered when they come back.
- **End-to-end encryption with forward secrecy**: every transmission and message gets a fresh
  key, wrapped to each recipient's hourly prekey with a one-time ephemeral key (X25519,
  AES-256-GCM, Ed25519 signatures). Relays and servers see only ciphertext. Old prekeys are
  erased after a configurable time (default 24 h), after which recorded traffic can't be
  decrypted.
- **Works without a server**: phones on the same network find each other (encrypted UDP
  beacons) and talk directly. Phones relay for each other: a phone with internet bridges LAN
  phones to the server, and LAN segments to each other. Fixed peer addresses (e.g. sites over a
  VPN) can be added too.
- **Several coordination servers**: the app connects to the nearest one that answers (latency
  probe) and fails over to the others, plus servers it learns from the federation.
- **NAT traversal**: private calls set up a direct phone-to-phone path with the server's help
  (hole punching), falling back to the server relay.
- **Battery**: idle, the app holds one quiet WebSocket. The server sends the keepalive pings
  (every 4 minutes by default), so the phone has no timers and no wake lock and can sleep.
  Audio hardware and wake locks are used only while someone is talking. The server sends voice
  only for the talkgroup you're on (unless "Hear all talkgroups" is on).
- **Replay**: the last 30 received transmissions can be played again (tap *Last:* on the radio
  display, or the replay button). Kept in memory only, never written to storage.
- **Radio UI from Radiomesh PTT**: big PTT button, talker/last-talker display, talk-permit tones,
  toggle mode, transmit limit, hold-to-alert button, Alerts tab (preset and custom
  alarm/notice/text messages), Samsung XCover/Top keys, emergency key.
- **Bluetooth speaker mics**: BTECH BS-22, Inrico B01/B02, PTT-Z01 and other Zello-compatible
  devices, headset buttons, and a "learn button" mode.
- **MDM managed configuration**: mesh key, talkgroups (name + key), coordination servers, and
  every setting. See [MDM.md](MDM.md).

## Getting started

1. Install the app on two or more phones.
2. On the first phone: menu > **Mesh key** > **Generate**, then **Copy** and share the key
   securely with the other phones (or agree on a long passphrase).
3. Add a talkgroup on each phone (menu > **Talkgroups** > **Add**): any name, and the same key on
   every phone (Generate one on the first phone and share it).
4. Phones on the same Wi-Fi now hear each other. To reach phones elsewhere, run a
   [coordination server](https://github.com/johnmeissner/ptt-coord-server) and add it under menu
   > **Coordination servers** (e.g. `ptt1.example.com:8443`; 8443 is the default port).

How it works on the wire: [PROTOCOL.md](PROTOCOL.md).

## Releases

Every push to `main` is built by GitHub Actions and published on the [Releases](../../releases)
page with the commits since the previous release as release notes:
`mesh-ptt-mdm-<version>.apk`, `mesh-ptt-user-<version>.apk`, `MeshPTT-Setup-<version>.exe` and
`MeshPTT-<version>-portable.zip`. The APKs are signed with the repository's
release key (`SIGNING_KEYSTORE_BASE64`, `SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS`,
`SIGNING_KEY_PASSWORD` secrets). Versions are `<VERSION file>.<build number>`.

## Building

```
./gradlew :app:assembleMdmDebug :app:assembleUserDebug
```

JDK 21 and Android SDK 36. The mesh core (`mesh/`) is plain Java with its own tests:

```
PTT_COORD_SERVER=/path/to/ptt-coord-server ./gradlew :mesh:meshTest
```

(Without `PTT_COORD_SERVER` the server integration tests are skipped.)

## License

GPLv3. Bluetooth PTT support and the radio UI come from Radiomesh PTT and the Radio fork of
[Mumla](https://github.com/quite/mumla). Crypto: [BouncyCastle](https://www.bouncycastle.org/).
