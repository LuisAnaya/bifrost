# Security model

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
