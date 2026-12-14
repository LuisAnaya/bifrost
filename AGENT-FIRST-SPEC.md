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

## Layer 2: events toward the agent — 1.22.0

The bridge watches and reports instead of waiting to be asked. The relay
gained an events channel (encrypted bodies, same model as the instruction
inbox, in the opposite direction): `POST /api/events`,
`GET /api/events/pending`, `POST /api/events/ack`. Reading never consumes;
the agent acks explicitly, so delivery is at-least-once and consumers
dedupe by event id. The app side is an outbox: emit points only queue
on-device (cap 200, oldest dropped), the relay loop flushes oldest-first,
and an event is never sent in plaintext (no E2E key means it stays
queued). First event set: device connected / disconnected (sustained,
reusing the connection watchdog's 60 s rule, so the agent and the owner
hear the same story), camera motion (debounced to one per 60 s; only
where the firmware delivers ONVIF events at all), live stream started /
stopped, service started / stopped (a restricted Direct Boot start queues
its event and delivers it after unlock, with its original timestamp).
`describe` exposes the event surface: pending-on-device count and the
event type list.

## Layer 3: typed actions and the UI surface — 1.23.0

The raw shell stays as the escape hatch; above it, the bridge now exposes a
typed action registry. `describe` (registry api 2) lists, per device, every
action as an object: its name and its parameters (name, type, required,
allowed values for enums). A new `act` command (POST /act locally, relay
kind `act`) invokes one action with a body of the form
`{"device": "tv", "action": "cast.volume_set", "params": {"level": 0.4}}`.
The bridge validates the call against the registry before running anything:
an unknown device, an unknown action, a missing required parameter or a
wrongly typed one is refused with a structured error
(`{"ok": false, "error": {"code": ..., "message": ..., "param": ...}}`,
codes: unknown_device, unknown_action, missing_param, invalid_param,
device_unavailable, not_found, ui_unavailable, exec_failed, internal).
Successful calls answer `{"ok": true, "action": ..., "device": ...,
"result": {...}}`. The first action set covers the input primitives of the
Android devices (key, tap, swipe, text, launch, app_stop, screenshot) and
wraps every existing Cast and camera action under `cast.*` and `camera.*`
names, so the typed surface and the raw commands can never drift apart.
The camera's `configure` action is deliberately not typed: pairing carries
a password and stays a UI flow.

The UI surface makes the hierarchy of the TV's or the phone's current
screen readable: a `ui` command (POST /ui locally, relay kind `ui`) runs a
UI hierarchy dump on the target device and answers either a compact nested
tree (class, resource id, text, content description, bounds, center, and
the interactive flags that are set) or, by default, a flat list of the
actionable elements with their tap centers. The matching typed action
`ui_tap` takes a text, description or id fragment and taps the center of
the first matching element, so an agent can act on what it reads instead
of guessing coordinates from a screenshot. Protected video surfaces still
return no pixels, but their hierarchy is metadata and reads normally;
apps that render without accessibility nodes answer ui_unavailable.

## Later layers (not yet scheduled)

- Senses: phone notifications, network and battery state as subscriptions.
- A real data plane: file push and pull without shell tricks.
- On-device scheduling and watchers ("at time T", "when X, do Y"), and a
  queue that waits for a sleeping device instead of failing.
- An on-device audit log of agent actions and an approval flow for
  destructive ones.
- More transports by device class (BLE, Matter, HDMI-CEC as its own surface).
