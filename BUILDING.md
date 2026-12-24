# Building from source

- JDK 17+, Android SDK with platform 35, Gradle 8.9+.
- `cd android && ./gradlew assembleDebug`
- Dependencies: `libadb-android` 3.1.1 (via JitPack), BouncyCastle,
  Conscrypt. In the reference build environment these are served from a
  seeded local Maven repository (`local-repo/`, not versioned) because the
  sandbox's Gradle cannot reach the public repositories; on a normal
  machine the public repositories work.

The ADB library is dual-licensed GPL-3.0-or-later / Apache-2.0; this project
elects **Apache-2.0**.

## Release signing

Every build is signed with a dedicated key kept outside this repository, so
releases always install as updates over earlier ones. The signer digest of
the current release is printed in [RELEASES.md](RELEASES.md); verify a new
build's digest matches before publishing it. (An early 1.4.0 build signed
with an ephemeral debug key was rejected by Android for this reason; see
the signing note on that release.)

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
