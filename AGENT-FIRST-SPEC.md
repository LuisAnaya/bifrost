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
stopped, service started / stopped.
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

## Layer 4: senses — 1.24.0

The bridge reports the host phone's own state through the layer-2 event
channel, so perception needs no polling from the agent. Battery events
fire when charging starts or stops and once per discharge when the level
crosses 20 percent; network events fire when the transport changes
(wifi, cellular, ethernet, none, with the metered flag). Phone
notifications become events too (`phone.notification` with the source
app, title and text), behind two explicit gates: the system's
notification-listener access for the app, and an in-app toggle that
defaults to off. `describe` gains a `senses` block with the live state
and both gates, so an agent can tell the difference between "nothing
happened" and "this sense is not enabled".

## Layer 5: a real data plane — 1.24.0

Files move between the agent and the phone's transfer folder through a
chunked, hash-verified protocol (`files` command): put_start, put_chunk
and put_finish (SHA-256 verified before the file lands under its final
name), get_start and get_chunk for downloads, list and delete. Chunks
are small enough to travel over the relay, so the same protocol works
on both transports; deleting a transferred file is a destructive action
and passes the layer-7 approval gate.

## Layer 6: on-device scheduling, watchers and the device queue — 1.24.0

The `automation` command stores one-shot schedules ("at time T, run
this command") and watchers ("when event X fires, run this command")
on the device; the bridge's existing 15-second watchdog executes what
is due. Commands name any existing command kind (act, cast, camera,
adb, batch, ui, files, ble, wake). When the target device is asleep or
disconnected, the command waits in a queue with an expiry (30 minutes
by default) and runs when the device returns, instead of failing.
Watcher executions never re-trigger watchers, and each watcher fires
at most once per 30 seconds. `describe` reports how many schedules,
watchers and queued commands exist.

## Layer 7: audit log and destructive approvals — 1.24.0

Every command the bridge executes, on either transport and including
scheduled and watcher executions, is appended to an on-device audit log
(timestamp, transport, command, outcome), readable and clearable
through the `audit` command. Actions declared destructive in the
registry (app_stop, the camera's device_reboot, file deletion) pass an
approval gate when the gate is enabled (the default): the bridge posts
a notification with Approve and Deny buttons and holds the command for
up to 90 seconds; a denial or a timeout answers the agent with the
structured error `approval_denied`. The panic command is unchanged: it
is its own emergency path and never waits for approval.

## Layer 8: more transports — 1.24.0

BLE becomes a generic GATT surface (`ble` command): scan with signal
strengths, connect to one peripheral, enumerate its services and
characteristics, read, write, and subscribe to notifications (values
arrive as `ble.value` events). Peripherals are addressed by their
Bluetooth address; vendor protocols stay the agent's business, driven
through this surface. A peripheral can also be paired, like the
camera: "Pair a device" gains a Bluetooth type whose scan list stores
the chosen peripheral's name and address on the phone. A paired
peripheral appears in Linked devices (with Forget) and in the
registry as a `ble_device`; the `ble` command then takes a `device`
parameter (the paired name, its list index, or its address) instead
of a raw address. Pairing also emits a `ble.paired` event (layer 2)
carrying the peripheral's name and address, so the agent learns of
the new device the moment it is linked and can research what it is
and what it exposes. The camera pairing flow emits the mirror event
`camera.paired` (host and the manufacturer/model label the pairing
test read), which suits a lighter lookup: the class is a standard
and the client already interrogates the device, so the agent's
added value there is the model's known firmware quirks. Android
pairing emits nothing: that class is fully self-describing over ADB. The bridge connects on demand and lets the
connection go after 90 idle seconds, so the peripheral's own app is
never blocked for long. Pairing stores no protocol knowledge: it is
identity only, for any BLE peripheral. HDMI-CEC gets a pragmatic surface on the TV
device: `cec.info` reads the TV's HDMI control state, `cec.on` and
`cec.off` use the platform's wake and sleep paths that CEC one-touch
play and standby ride on. Matter is deliberately not in this layer:
commissioning on Android lives in the platform's own flows (Google
Home and Play services), not in something a bridge app can host; a
future layer can revisit it if the platform opens a embeddable path.

## Later layers (not yet scheduled)

- Multi-agent support (per-agent tokens, scopes, a single-driver
  arbitration) and relay multi-tenancy live in the product roadmap,
  not in this bridge spec.

## Layer 10: activity and presence — 1.31.0

Two kinds of facts join the registry, both read live and both also
reported as events on transitions, so an agent reasons about the room
instead of scraping raw dumps.

Activity (`describe.activity`, per Android device): the screen state
(awake, asleep, dozing, dreaming), the foreground app's package, and
the current media session (owning app, playback state, title and
artist), parsed on-device from the device's own system services. The
watchdog samples every 45 seconds while a device is linked and emits
`activity.screen` on screen transitions and `activity.media` when
the playing item or its state changes (including a final stopped
event when playback ends). A device that is not linked reports only
its connection state.

Presence (`describe.presence`): the owner marks the current Wi-Fi
network as home once (More, Permissions, Home network; reading the
network's identity needs the location permission, requested at that
moment). The bridge derives home, away or unknown on-device: home
the moment the marked network is associated, away only after two
minutes on any other state, so a brief roam does not flap.
`presence.changed` events carry only the state and its basis
(`wifi`); the network's name and address stay on the phone. No GPS
is used.

Watcher refinement (1.32.0): a watcher may carry a `match` object of
key/value pairs that the event's data must equal (compared by string
form) for the watcher to fire. Until now watchers matched only the
event type and device, so one event type could not drive different
commands per state; with a match, `presence.changed` can fire one
command when the state becomes home and another when it becomes
away. The event payload was already delivered to the automation
layer's call site; it is now part of the watcher decision.

Retirement note (1.33.0): the in-app agent surface is gone. The Agent
tab, its composer, the floating voice bubble, the speech-recognition
chain and the read-aloud replies were removed: as a way to talk to an
agent they duplicated the agent's own chat and voice surfaces, and
the instruction history only ever mirrored what the app itself had
sent. The relay instruction inbox remains as infrastructure at the
API level (post, claim, reply, always E2E-encrypted); if a second
producer ever appears, an in-app view can return as a relay view.
