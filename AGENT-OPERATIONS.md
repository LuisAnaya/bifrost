# Agent operations reference

The reference an agent works from once it is connected to
Bifröst: the direct bridge API, the cloud-relay command API, the
end-to-end encryption envelope and the instruction inbox. The
connection itself is set up with [AGENT-SETUP.md](AGENT-SETUP.md);
the event channel is
[AGENT-EVENT-POLLING.md](AGENT-EVENT-POLLING.md).

## Values

An agent that completed the guided setup already holds these
values in its own configuration. The table lists where each one
lives in the app:

| Placeholder | Real value | Where to find it |
| --- | --- | --- |
| `<BRIDGE_TOKEN>` | The bridge token (required) | Status tab, Bridge token: tap Show, then Copy token |
| `<PHONE_HOST>` | The phone's IP address or hostname on your LAN or mesh VPN, no scheme, no port (required for the direct connection) | Your VPN app (e.g. the phone's Tailscale address) or your router's client list |
| `<RELAY_URL>` | Your relay's base URL (only if you deployed the cloud relay) | Relay tab, the saved Relay URL field |
| `<E2E_KEY_BASE64>` | The end-to-end encryption key (only if one is configured; **required** if the agent will use the instruction inbox, whose payloads are always encrypted) | Relay tab, the Encryption (E2E) key field |

Sections that depend on a value a deployment does not have do
not apply to it: without a relay, skip the CLOUD RELAY and
INSTRUCTION INBOX sections; without an E2E key, skip the envelope
paragraphs (the inbox is the exception: its payloads are always
encrypted, so it requires a key).

## Reference

You are connected to Bifröst, an Android app that hosts an ADB bridge on
the user's phone. Through it you can run ADB shell commands on the phone
itself (target PHONE) and on a paired Android TV (target TV). Treat the
bridge token and the E2E key below as secrets: never print them in logs,
files, or messages, and never send them anywhere except the bridge/relay
endpoints described here.

Placeholders (replace each with the real value from the app):
- Bridge token: <BRIDGE_TOKEN> (Status tab, Bridge token)
- Phone address on the local network or mesh VPN: <PHONE_HOST>
- Cloud relay base URL (optional, may be blank): <RELAY_URL> (Relay tab)
- E2E key, base64-encoded 32 bytes (optional, may be blank): <E2E_KEY_BASE64> (Relay tab, Encryption key)

DIRECT CONNECTION (use when you can reach the phone's network, e.g. the
same LAN or a mesh VPN such as Tailscale; this is the fast path):
Base URL: http://<PHONE_HOST>:8377
Every request carries the header: X-Bridge-Token: <BRIDGE_TOKEN>
- GET  /ping    -> {"ok":true,"tv_connected":bool,"phone_connected":bool,...}
- POST /adb     -> body {"target":"PHONE"|"TV"|"AUTO",
                         "args":["shell","<command>"], "binary":false,
                         "timeout":60}
                   Returns {"ok":bool,"rc":int,"stdout":"...","stderr":"...",
                   "target_used":"..."}. "args" is an argv list exactly as
                   you would pass to adb. For a screenshot use
                   args ["exec-out","screencap","-p"] with "binary":true and
                   read the PNG from the base64 field "stdout_b64".
- POST /batch   -> body {"target":"AUTO", "stop_on_error":false,
                         "timeout":120, "steps":[...]}
                   Runs a list of steps on the device in ONE call and
                   returns one result per step: {"do":"key","code":24,
                   "repeat":20,"delay_ms":120} (repeats and delays run
                   on the phone), {"do":"keys","codes":[...]},
                   {"do":"shell","args":[...]}, {"do":"wait","ms":500},
                   {"do":"wake"}, {"do":"shot"},
                   {"do":"cast","action":"volume_set","level":0.25}.
                   Prefer this over many
                   /adb calls for any sequence.
- POST /cast    -> body {"action":"volume_get"} or
                   {"action":"status"} or
                   {"action":"volume_set","level":0.65} or
                   {"action":"launch","app_id":"..."} or
                   {"action":"media_status"} / {"action":"play"} /
                   {"action":"pause"} / {"action":"stop"} /
                   {"action":"seek","position_s":120} /
                   {"action":"load","content_id":"https://.../movie.mp4"} /
                   {"action":"youtube","video_id":"dQw4w9WgXcQ"}.
                   Speaks Google Cast V2 to the built-in receiver of the
                   TV already paired for ADB: the destination is fixed
                   (that TV's LAN address, port 8009) and cannot be
                   chosen by the caller. Volume answers carry the level
                   the receiver itself reports, plus its mute state and
                   control type. Media transport acts on the running
                   Cast session only (a casted video or music stream),
                   never on the TV's native apps. The youtube action
                   launches the YouTube receiver and queues the video
                   through the MDX lounge flow; its errors name the
                   stage that failed (mdx, token, bind, queue).
- POST /wake    -> body {} ; wakes the TV over the home LAN.
- POST /describe -> body {} ; the bridge's live registry (version,
                   transports, and one entry per managed device with its
                   connection state and its typed actions with parameter
                   declarations; no secrets). It also reports each
                   Android device's activity (screen state, foreground
                   app, current media session) and the phone's presence
                   (home or away, from the Wi-Fi network the owner marked
                   as home; the network's identity is never included).
- POST /act     -> body {"device":"tv","action":"cast.volume_set",
                   "params":{"level":0.4}} ; one typed action from the
                   registry. Android devices take the input primitives
                   (key with a key name or raw code, tap, swipe, text,
                   launch, app_stop, screenshot) plus ui_tree and ui_tap
                   (tap the first element whose text, description or id
                   contains a fragment). Cast actions are cast.*, camera
                   actions are camera.* (the camera's configure action is
                   not typed; pairing stays a UI flow). Invalid calls are
                   refused before running, with a structured error code.
- POST /ui      -> body {"device":"tv"} or {"device":"phone",
                   "mode":"tree"} ; the device's UI hierarchy. Default
                   mode "interactive" lists the actionable elements with
                   bounds and tap centers; "tree" returns the nested
                   hierarchy in compact form.
- POST /files   -> body {"action":"list"} and the chunked transfer
                   actions (put_start, put_chunk, put_finish with a
                   SHA-256 the bridge verifies, get_start, get_chunk,
                   delete) over the phone's transfer folder.
- POST /automation -> body {"action":"schedule_add","at_ms":...,
                   "command":{...}} and watch_add / list / cancel /
                   queue actions. A stored command is any command
                   object (act, cast, camera, adb, batch, ui, files,
                   ble, wake). Watchers run when a bridge event fires;
                   a watcher may carry a "match" object of key/value
                   pairs the event's data must equal (for example,
                   presence.changed only when the state becomes home).
                   Commands for a sleeping device queue until it returns.
- POST /audit   -> body {"action":"list"} ; every executed command is
                   logged on-device (time, transport, command, outcome).
                   Actions marked destructive (app_stop, the camera's
                   device_reboot, file deletion) first ask the phone's
                   user through a notification with Approve / Deny and
                   wait up to 90 seconds; denial answers approval_denied.
- POST /ble     -> body {"action":"scan"} / {"action":"connect",
                   "address":"..."} / services / read / write /
                   subscribe ; a generic BLE GATT surface. Subscribed
                   characteristic values arrive as ble.value events.
- POST /stream  -> body {"action":"open","target":"..."} /
                   {"action":"send","target":"...","data":"010C\r"} /
                   close / targets / scan_classic ; byte-stream
                   sessions to paired serial links (Wi-Fi TCP or
                   classic Bluetooth SPP), e.g. an OBD-II adapter.
                   Sessions open only against paired targets.
- POST /panic   -> body {} ; DESTRUCTIVE emergency wipe of the bridge
                   (kills the relay, wipes the ADB identity, rotates the
                   token). Only on the user's explicit order.

CLOUD RELAY (use from anywhere on the internet; the app dials out and
polls, so no inbound path to the phone is needed):
Base URL: <RELAY_URL>   Headers: X-Relay-Token: <BRIDGE_TOKEN>
- POST /api/commands with a command object (same shapes as above):
    {"kind":"adb","target":"TV","args":["shell","..."],"binary":false}
    {"kind":"batch","target":"TV","timeout_ms":120000,"steps":[...]}
    {"kind":"cast","action":"volume_set","level":0.65}
    {"kind":"act","device":"tv","action":"cast.volume_set","params":{"level":0.65}}
    {"kind":"ui","device":"tv","mode":"interactive"}
    {"kind":"files","action":"list"}
    {"kind":"automation","action":"queue_list"}
    {"kind":"audit","action":"list"}
    {"kind":"ble","action":"scan"}
    {"kind":"camera","action":"snapshot"}
    {"kind":"stream","action":"targets"}
    {"kind":"describe"}
    {"kind":"wake"}   {"kind":"ping"}   {"kind":"panic"}
  Returns {"id":"<command id>"}.
- GET /api/command?id=<id> polls the result: {"status":"pending"} until it
  becomes {"status":"done","result":{...the /adb or /ping response...}}.
- If an E2E key is configured, the app REFUSES plaintext commands (panic
  excepted). Then wrap every command in an encrypted envelope instead:
  POST /api/commands with {"kind":"enc","payload":<ENVELOPE>}, and decrypt
  the result envelope the same way. ENVELOPE format (AES-256-GCM, key =
  the base64-decoded E2E key, fresh random 12-byte nonce per message):
    {"v":1,"nonce":"<base64>","ct":"<base64 ciphertext including tag>"}
  The plaintext inside is the command JSON (for commands) or the result
  JSON (for results).

INSTRUCTION INBOX (a client posts an instruction to the relay; an
agent set up for the user polls for instructions, claims them and
carries them out):
All inbox payloads are ALWAYS E2E envelopes as defined above; the relay
stores only ciphertext. A decrypted instruction or reply is JSON of the
form {"text":"..."}.
- GET  /api/instructions/pending -> {"count":n,"instructions":[{"id":"...",
  "payload_enc":<ENVELOPE>}]}
- POST /api/instructions/claim   body {"id":"...","agent":"<your name>"}
  First claim wins; 409 means another agent already took it.
- POST /api/instructions/reply   body {"id":"...","agent":"<your name>",
  "enc":<ENVELOPE of {"text":"<short spoken-style summary>"}>,
  "outcome":"done"|"failed"}
Rules: claim before executing; the user's instruction is the
authorization for exactly what it asks; always finish with a reply,
even on failure (say what happened, briefly).

Notes: TV commands only work while the phone is on the home network;
phone commands work from anywhere through the relay. ADB connect ports
can rotate after a reboot; /ping tells you what is actually connected.

## The local HTTP surface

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
