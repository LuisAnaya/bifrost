<p align="center">
  <img src="bifrost-icon.png" width="112" alt="Bifröst app icon">
</p>

# Bifröst

A native Android app that hosts a small, token-gated HTTP bridge on the phone
and drives the phone itself and a TV over ADB (Android Debug Bridge, TLS
wireless debugging). It exists so an AI agent on another machine can control
both devices through one stable endpoint, without a PC, a USB cable, or a
terminal emulator in the middle.

## Download

See [RELEASES.md](RELEASES.md) for the current version, its SHA-256 checksum
and the download link.

## Signing

Every build is signed with a dedicated key kept outside this repository, so
releases always install as updates over earlier ones. The signer digest of
the current release is printed in [RELEASES.md](RELEASES.md); verify a new
build's digest matches before publishing it. (An early 1.4.0 build signed
with an ephemeral debug key was rejected by Android for this reason; see
the signing note on that release.)

## What it does

- Runs an HTTP server on port **8377** in a foreground service, with a partial
  wake lock, and restarts it at boot.
- Holds its **own ADB identity** (RSA key pair + self-signed certificate,
  generated on first run and kept in the app's private storage).
- Pairs that identity once with each target device (the phone itself and a
  TV), then keeps one TLS ADB connection per target.
- Executes shell commands on the targets and returns stdout/stderr, including
  binary output (screenshots) as base64.
- The cloud relay keeps an **instruction inbox**: encrypted instructions
  posted to the relay are claimed, executed and answered by an agent. The
  app ships no composer or voice input of its own; the inbox lives at the
  relay API level, as an agent channel.
- **Cast from the share sheet**: Bifröst appears in Android's share sheet
  as "Cast to TV". Share a YouTube link and it plays on the paired TV
  through its YouTube app; share a direct media URL and it loads on the
  TV's media receiver; share a video file and the app serves it to the
  receiver over your LAN from the phone (a one-file, token-guarded,
  range-capable built-in server) and plays it the same way.

### Endpoints

All requests need the header `X-Bridge-Token: <token>` (constant-time
comparison). The token is generated on first run and shown in the app
(Show token / Copy token).

| Method | Path       | Body / result |
| ------ | ---------- | ------------- |
| GET    | `/ping`    | `{ok, tv_connected, tv_endpoint, phone_connected, phone_endpoint}` |
| POST   | `/adb`     | `{args: [...], binary, timeout, target}` → `{ok, rc, stdout \| stdout_b64, stderr, target_used}` |
| POST   | `/batch`   | `{steps: [...], stop_on_error, timeout, target}` → `{ok, results: [...], stopped_at, target_used}`; runs key repeats, shell commands, waits, wake and screenshots on the device in one call |
| POST   | `/cast`    | `{action, ...}` → the TV receiver's own answer; Cast V2 to the paired TV's built-in receiver (fixed LAN destination, port 8009): `volume_get`, `status`, `volume_set` with `level` 0..1 read back from the receiver, `launch` with `app_id`, media transport of the running Cast session (`media_status`, `play`, `pause`, `stop`, `seek` with `position_s`, `load` with `content_id`), and `youtube` with `video_id` |
| POST   | `/camera`  | `{action, ...}` → the camera's own answer; ONVIF to the one configured camera (set once with the `configure` action: LAN `host` and `password`, the password kept in Keystore-backed storage): `info`, `profiles`, `snapshot` (JPEG as `data_base64`; ONVIF snapshot first, RTSP frame grab as fallback), `stream_url`, `ptz_move` with `direction`, `ptz_stop`, `presets`, `goto_preset`, `show_tv` and `stop_tv` (frames from the RTSP stream shown on the TV's Cast receiver, refreshed every few seconds) |
| POST   | `/describe`| The bridge's live registry (api 2): its own version and transports, one entry per managed device (host phone, paired Android device or TV, paired ONVIF camera) with connection state and its typed actions (name plus parameter declarations: type, required, allowed values), plus the event surface (types and how many events are queued on-device), each Android device's activity (screen state, foreground app, current media session with playback state, title and artist) and the phone's presence (home or away, and since when, derived on-device from the Wi-Fi network the owner marked as home; the network's identity itself is never included). No secrets are included |
| POST   | `/act`     | `{device, action, params}` → one typed action from the registry `describe` publishes (input primitives `key`, `tap`, `swipe`, `text`, `launch`, `app_stop`, `screenshot`, `ui_tree`, `ui_tap` on the Android devices; every Cast action as `cast.*`; every camera action as `camera.*`). Calls are validated before anything runs; failures answer `{ok: false, error: {code, message, param?}}` with stable codes (`unknown_device`, `unknown_action`, `missing_param`, `invalid_param`, `device_unavailable`, `not_found`, `ui_unavailable`, `exec_failed`, `approval_denied`, `internal`) |
| POST   | `/ui`      | `{device, mode?, max_nodes?}` → the target device's UI hierarchy: `interactive` (default) answers the flat list of actionable elements with bounds and tap centers; `tree` answers the compact nested tree |
| POST   | `/files`   | `{action, ...}` → the data plane over the phone's transfer folder: `list`, `put_start` / `put_chunk` / `put_finish` (SHA-256 verified), `get_start` / `get_chunk`, `delete` (destructive: passes the approval gate) |
| POST   | `/automation` | `{action, ...}` → on-device scheduling and watchers: `schedule_add` / `schedule_list` / `schedule_cancel`, `watch_add` / `watch_list` / `watch_cancel`, `queue_list` / `queue_clear`. A watcher may carry a `match` object: key/value pairs the event's data must equal for the watcher to fire, so one event type can drive different commands per state (for example `presence.changed` with `{"state": "home"}`). Commands whose target device is asleep wait in a queue (30 min default expiry) instead of failing. A schedule also arms an exact alarm for its minute, so it fires on time even while the phone sleeps (the periodic check remains as a backstop; the exact-alarm permission is offered in More, Permissions). The relay poll restarts itself if it stalls and polls immediately when connectivity returns |
| POST   | `/audit`   | `{action}` → the on-device audit log of executed commands: `list` (latest entries: time, transport, command, outcome) or `clear` |
| POST   | `/ble`     | `{action, ...}` → generic BLE GATT surface: `scan`, `connect`, `disconnect`, `services`, `read`, `write`, `subscribe` (values arrive as `ble.value` events), `status`. A peripheral paired in the app (Pair a device → Bluetooth device) appears in Linked devices and in the registry, and can be passed as `device` (its name, index or address) instead of a raw `address`; connections are released after 90 idle seconds |
| POST   | `/stream`  | `{action, ...}` → serial links: byte-stream sessions to paired targets over Wi-Fi TCP or classic Bluetooth (RFCOMM/SPP): `targets`, `pair`, `unpair`, `scan_classic`, `open`, `send`, `close`, `status`. A session can only be opened against a target paired in the app (Wi-Fi targets under Pair a device → Serial link, classic Bluetooth targets under Pair a device → Bluetooth device) and referenced by id, name or index; `send` writes text or hex and reads until a terminator string (default `>`, the ELM327 prompt), a quiet period, or a timeout. A TCP target may name its own Wi-Fi network, in which case the session binds to that network without changing the phone's default route |
| POST   | `/wake`    | Wakes the TV via its LAN endpoint and confirms it reports Awake |
| POST   | `/discover`| Lists ADB mDNS services heard on the local network |
| POST   | `/panic`   | Confirms, then the bridge destroys itself (see Security model) |

`target` is `"AUTO"` (the TV), `"PHONE"` (this phone), or an explicit
`host:port`. `args` supports `shell` and `exec-out` commands, which is the
surface the agent-side client uses (input injection, app launches, dumpsys,
screencap).

## Connectivity: how the agent reaches the phone

Bifröst itself has **no VPN dependency**: the server binds all interfaces on
port 8377 and answers on any network the phone is joined to, and the app's
own ADB connections go to the phone itself (loopback) and to the TV's LAN
address. What a deployment needs is simply **an IP path between the agent
machine and the phone**:

| Option | When it fits |
| ------ | ------------ |
| Same LAN | The agent runs on a machine on the home Wi-Fi. No VPN at all; use the phone's LAN address. |
| Mesh VPN | The agent is remote or sandboxed. Tailscale, ZeroTier, a self-hosted WireGuard/Headscale, Cloudflare WARP, any of them: the app neither knows nor cares which. |
| Port forwarding + dynamic DNS | Works, but exposes the port to the open internet. Not recommended; the token gate is the only protection. |
| Cloud relay | The phone dials out to a relay and the agent meets it there, so no inbound path is needed at all. Implemented since 1.1.0; works on any internet connection, mobile data included. Since 1.2.0 relay commands and results are end-to-end encrypted (AES-256-GCM) with a key the relay never sees. |

The **reference deployment uses Tailscale** for a mundane reason: the agent
runs in a sandboxed VM whose only route to the home is the tailnet tunnel,
and the phone's home LAN is behind NAT. Any equivalent path would do; if
the bridge seems dead, "the VPN dropped" is the first thing to check
(see Troubleshooting).

## Installation

1. Download the APK from [RELEASES.md](RELEASES.md) and install it
   (sideloading; allow installs from your browser/files app once).
   Later updates arrive inside the app: More → Check for updates reads
   this repo's releases (Stable channel) or the per-PR test builds
   (Tests channel) and installs the chosen build after verifying its
   SHA-256.
2. Open Bifröst. Its ADB identity is generated automatically.
3. **Pair the phone** (once):
   - On the same phone: Settings → Developer options → **Wireless debugging**
     → *Pair device with pairing code*. Leave the dialog open.
   - In Bifröst, *Pair a device* → target **Phone**, enter the pairing port
     and the 6-digit code, tap **Pair device**. It then connects and runs a
     self-test automatically.
   - If the phone connection is ever lost, the *Linked devices* card
     reconnects: leave the connect port blank for auto-discovery, or type the
     current port from the Wireless debugging main screen.
4. **Pair the TV** (once): same flow, with the TV's own pairing dialog
   (Developer options → Wireless debugging on the TV) and target **TV** in
   Bifröst. The TV endpoint (the address shown on the TV's Wireless debugging screen, for example `192.168.1.100:5555`) can be edited in
   the *Linked devices* card.
5. Tap **Start** in the Server card. The bridge answers on the phone's
   network addresses at port 8377.

Notes:

- Pairing survives wireless-debugging toggles and reboots; only the
  **connect port rotates**. Re-pairing is needed only if you revoke the
  pairing on the target or factory-reset it.
- For remote reachability the agent machine and the phone are usually joined
  by a VPN (the reference setup uses Tailscale). If the bridge seems dead,
  check the VPN first: it is the most common cause.

Prefer the same steps as a guided walkthrough, including how to
choose between the same-network, mesh-VPN and cloud-relay routes?
See [USER-SETUP.md](USER-SETUP.md).

## Usage

The agent side talks plain HTTP+JSON. Example:

```bash
curl -s http://<phone-ip>:8377/ping -H "X-Bridge-Token: $TOKEN"

curl -s http://<phone-ip>:8377/adb -H "X-Bridge-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"args":["shell","input keyevent 224"],"target":"AUTO"}'
```

The app itself is the control panel: server start/stop, the token, the
linked devices with live status and per-device tests, pairing, and an About
section. Day to day, nothing in the app needs touching.

## Agent setup

Bifröst is built to be operated by an AI agent. Paste the bootstrap
prompt below into your agent. It contains no secrets: the agent
follows [AGENT-SETUP.md](AGENT-SETUP.md) step by step, asks you for
each value as it needs it, stores the secrets in its own
configuration, and verifies the connection as it goes. Owners who
prefer to walk the setup themselves have the same steps, written
for humans, in [USER-SETUP.md](USER-SETUP.md).

Once connected, the agent works from
[AGENT-OPERATIONS.md](AGENT-OPERATIONS.md) (commands, the
instruction inbox, the encryption envelope) and
[AGENT-EVENT-POLLING.md](AGENT-EVENT-POLLING.md) (how bridge events
reach it).

```text
You are going to connect to Bifröst, an Android app that hosts an ADB
bridge on my phone, so you can operate it on my behalf.

Do not improvise the setup. Follow the setup guide in the Bifröst
repository, AGENT-SETUP.md, step by step:
https://github.com/LuisAnaya/bifrost/blob/main/AGENT-SETUP.md

How to work through it:
- Ask me for each value the guide needs (the relay URL, the relay
  token and the E2E key, or, for a direct connection, the phone's
  address and the bridge token), one at a time and only when the
  guide reaches the step that needs it. I will copy each value from
  the app as you ask.
- Store every secret in your own configuration with owner-only
  permissions. Never print a secret back to me, write one into a
  project file, or commit one anywhere.
- Run each verification the guide describes (relay health, token
  authentication, end-to-end decryption) and do not move to the next
  step until the current one passes. If a step fails, work through
  the guide's troubleshooting table before asking me to change
  anything in the app.
- When the connection works, read AGENT-OPERATIONS.md in the repository for the command
  and instruction-inbox APIs, and AGENT-EVENT-POLLING.md for how
  how bridge events reach you. Then tell me, briefly: how you are
  connected, what you verified, and how events will be delivered.
```

## Troubleshooting

| Symptom | Likely cause and fix |
| ------- | -------------------- |
| Bridge unreachable from the agent | VPN disconnected on the phone (check Tailscale), or the server is stopped (open Bifröst, tap Start). A dead port and a live-but-wrong-token request behave differently: wrong token returns `403 {"ok":false,"error":"bad token"}`. |
| `Pair failed: SSLException ... exportKeyingMaterial` | Platform Conscrypt on Android 17 removed the internal API the pairing protocol needs. Bifröst bundles Conscrypt for this; if you see the error, the build is missing it. |
| Phone target not found | Wireless debugging is off, or its connect port rotated and auto-discovery was filtered (some vendors filter multicast). Type the current port from the Wireless debugging screen into the Phone connect port field once. |
| TV not found at cached endpoint | TV is in deep standby with its network off (set its energy mode to the always-connected option), or its endpoint changed. The TV does not advertise mDNS and its connect port can change on reboot; the bridge re-discovers the port automatically by scanning the TV's last known address and verifying the device model, so give it a minute, and re-check the address on the TV's Wireless debugging screen if it stays unresolved. |
| Server will not start | Port 8377 is already bound, e.g. the retired Termux server is still running. Stop it (`bridge-ctl stop` in Termux) and start Bifröst again. |
| Connections drop when the phone idles | Exclude Bifröst from battery optimization. The service already holds a wake lock; aggressive vendor power saving can still kill it. |
| Everything worked, then the phone screen/network glitched after a DeX session | Known environmental quirk of the reference setup: when a USB-C dock/DeX display disconnects, the phone can briefly lose its network (wireless debugging shows "IP address & Port: unavailable") and the VPN drops. Reconnect Wi-Fi and the VPN; the bridge recovers on its own. |

## Security model

- The HTTP server binds all interfaces but every request requires the
  192-bit token; there is no unauthenticated endpoint.
- ADB traffic itself is mutually authenticated TLS: targets only accept
  connections from paired keys, and Bifröst's key never leaves the app's
  private storage.
- Pairing requires the one-time 6-digit code shown on the target's screen,
  so physical/proximate access is required to enroll a new controller.
- Since 1.3.0 the bridge token and the relay E2E key are stored encrypted
  with an Android Keystore key, and the token can be rotated from the app
  (Rotate token, with confirmation).
- Relay traffic is end-to-end encrypted (AES-256-GCM) with a key shared
  only by the app and the agent's client; the relay stores only the
  token's SHA-256 hash and ciphertext. While a key is configured, the app
  refuses plaintext relay commands, so a relay or database compromise can
  neither read nor inject commands. Panic is the single exception (below).
- **Panic (1.4.0):** an authenticated `panic` command (local `/panic` or
  via the relay) makes the bridge destroy itself after confirming: relay
  disabled, devices disconnected, the app's ADB identity wiped (pairings
  become useless without its key), the E2E key cleared, the token rotated
  and the service stopped. Panic is sent unencrypted by design: it carries
  no payload, a forged one can only cost availability, and it must work
  on a locked phone where the bridge cannot decrypt.
- The residual risk is the standard one for wireless debugging: while it is
  enabled, any previously paired key can connect. The reference setup keeps
  the phone's wireless debugging on at home only.

## Building from source

- JDK 17+, Android SDK with platform 35, Gradle 8.9+.
- `cd android && ./gradlew assembleDebug`
- Dependencies: `libadb-android` 3.1.1 (via JitPack), BouncyCastle,
  Conscrypt. In the reference build environment these are served from a
  seeded local Maven repository (`local-repo/`, not versioned) because the
  sandbox's Gradle cannot reach the public repositories; on a normal
  machine the public repositories work.

The ADB library is dual-licensed GPL-3.0-or-later / Apache-2.0; this project
elects **Apache-2.0**.

## Layout

- `android/` — the app (Kotlin, no Compose; programmatic Views).
  - `BridgeServer.kt` — the HTTP protocol.
  - `Connections.kt` — target registry, discovery, shell execution, wake.
  - `AdbIdentity.kt` / `DeviceConnection.kt` — the shared ADB identity and
    per-target connections.
  - `BridgeService.kt` / `BootReceiver.kt` — foreground service and boot
    autostart.
  - `MainActivity.kt` — the control screen.
  - `RelayClient.kt` / `RelayCrypto.kt` — the cloud relay poll loop and
    the end-to-end encryption.
  - `Describe.kt` / `Actions.kt` / `UiTree.kt` — the live registry, the
    typed action surface and the UI hierarchy reader.
  - `EventOutbox.kt` — the on-device event queue toward the agent.
  - `Automation.kt` / `ScheduleAlarms.kt` — schedules, watchers, the
    device queue and the exact alarms behind them.
  - `Senses.kt` — notification and sensor facts.
  - `ActivityState.kt` / `Presence.kt` — per-device activity (screen,
    foreground app, media) and Wi-Fi presence.
  - `ApprovalGate.kt` / `Audit.kt` / `Notifier.kt` — destructive-action
    approvals, the audit log and the app's notifications.
  - `CastClient.kt` / `MediaServer.kt` / `ShareCastActivity.kt` — the
    Cast V2 client, the one-file LAN media server and the share-sheet
    casting entry point.
  - `CameraClient.kt` / `RtspClient.kt` / `HlsLive.kt` /
    `WsDiscovery.kt` / `CameraEvents.kt` — the ONVIF camera surface,
    RTSP, the live view and camera events.
  - `BleClient.kt` — the generic BLE GATT surface.
  - `StreamLinks.kt` / `LinkDiagnostic.kt` — serial link sessions
    (Wi-Fi TCP and classic Bluetooth) and the on-device diagnostic
    profiles.
  - `Transfers.kt` — the chunked file data plane.
  - `Updater.kt` / `UpdateProvider.kt` — in-app updates from this
    repo's releases.
  - `Panic.kt` — the self-destruct path.
- `AGENT-FIRST-SPEC.md` — the agent-first design layers and their state.
- `RELEASES.md` — version history and downloads.
