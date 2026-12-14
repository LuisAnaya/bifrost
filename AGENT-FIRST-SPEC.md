# Agent-first bridge: roadmap

Bifröst started as a remote control: an agent sends commands, devices obey.
An agent-first bridge needs more than actuation. This spec tracks the layers
that turn the bridge into something an agent can discover, watch and reason
about without out-of-band knowledge. Each layer ships as its own pull request
through the usual flow (branch, `build` label, owner tests, merge, release).

## Layer 1: self-description (registry) — 1.21.0

A `describe` command (local `POST /describe`, relay kind `describe`) answers
with the bridge's own registry as structured JSON:

- `bridge`: app version (name and code), registry `api` version, transports.
- `devices`: one entry per device the bridge manages.
  - The host phone: model, Android version, connection state, endpoint,
    battery level.
  - The paired Android device or TV: model (as learned at pairing),
    connection state, endpoint.
  - The paired ONVIF camera, present only while paired: address, label,
    live-stream state, motion-monitor state.
  - Each entry lists its `actions`: the exact action names its command
    accepts, so an agent learns the surface from the bridge itself.
- `commands`: the bridge-level commands (adb, batch, cast, camera, wake,
  discover, describe, panic).

Rules: no secrets (never passwords, tokens or keys), no data the agent could
not already reach with its existing access; state is read live at call time.
Firmware-dependent camera actions are listed because the client supports
them; a given unit may still refuse one at call time, which surfaces as that
command's normal error.

## Layer 2: events toward the agent

The bridge watches and reports instead of waiting to be asked. Needs a relay
events channel (encrypted bodies, same model as the instruction inbox, in the
opposite direction) plus an app outbox. First event set: device connected /
disconnected (sustained), camera motion (where the firmware delivers it),
live stream started / stopped, service started / stopped. The agent polls or
long-polls pending events and acknowledges them.

## Later layers (not yet scheduled)

- Typed actions with schemas and structured errors over the raw shell, plus
  the phone's UI hierarchy as a readable surface.
- Senses: phone notifications, network and battery state as subscriptions.
- A real data plane: file push and pull without shell tricks.
- On-device scheduling and watchers ("at time T", "when X, do Y"), and a
  queue that waits for a sleeping device instead of failing.
- An on-device audit log of agent actions and an approval flow for
  destructive ones.
- More transports by device class (BLE, Matter, HDMI-CEC as its own surface).
