<p align="center">
  <img src="bifrost-icon.png" width="112" alt="Bifröst app icon">
</p>

# Bifröst

A native Android app that hosts a small, token-gated HTTP bridge on the phone
and drives the phone itself and a TV over ADB (Android Debug Bridge, TLS
wireless debugging). It exists so an AI agent on another machine can control
both devices through one stable endpoint, without a PC, a USB cable, or a
terminal emulator in the middle.

**Download:** the current version, its SHA-256 checksum and the APK
live in [RELEASES.md](RELEASES.md).

## Guides

Everything else lives in the guide it belongs to:

| Document | What it covers |
| -------- | -------------- |
| [USER-SETUP.md](USER-SETUP.md) | **For owners.** Install and pair the app, choose how your agent reaches the phone (same network, mesh VPN such as Tailscale, or the cloud relay), and the prompt that hands control to your agent. |
| [AGENT-SETUP.md](AGENT-SETUP.md) | **For agents.** Connect to a deployment step by step: credentials, verification, and how the event channel is proven end to end. |
| [AGENT-OPERATIONS.md](AGENT-OPERATIONS.md) | **For agents.** The working reference once connected: the direct and relay APIs, the encryption envelope, the instruction inbox, and the local HTTP surface. |
| [AGENT-EVENT-POLLING.md](AGENT-EVENT-POLLING.md) | **For agents.** Consuming the bridge's event stream, with a runnable reference poller in [`examples/event_poller.py`](examples/event_poller.py). |
| [SECURITY.md](SECURITY.md) | The security model: the token gate, paired ADB identities, end-to-end relay encryption, and the panic command. |
| [BUILDING.md](BUILDING.md) | Building from source, release signing, and the repository layout. |
| [RELEASES.md](RELEASES.md) | Version history, downloads and checksums. |

## License

Bifröst Personal Use License; see [LICENSE](LICENSE).
