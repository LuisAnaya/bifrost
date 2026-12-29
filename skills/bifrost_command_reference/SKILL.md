# Bifröst Command Reference

Read the Bifröst core skill first; this reference assumes its safety rules. It gives the literal syntax for the bridge client and the relay API. Every environment-specific value is a placeholder: `<bridge>` is the bridge client program in your own setup, `<RELAY_URL>` is the relay base URL configured for your installation, `<host:port>` is a device endpoint the owner or the app gives you, and `<TOKEN>` stands for a credential you must never type, print, or paste anywhere (the client reads it from its own credential file; you never handle it directly).

## Two transports, one command set

```
<bridge> <command> [args]            local transport (bridge on the home LAN)
<bridge> --relay <command> [args]    relay transport (same commands, via the cloud relay)
```

- Most commands work identically on both transports: `ping`, `wake`, `batch`, `vol`, `cast`, `cam`, `describe`, `act`, `ui`, `audit`, `files`, `automation`, `ble`, `stream`, `adb`, `padb`, `shot`, `pshot`, `panic`.
- Relay-only commands: `doctor`, `inbox`, `events`, `events-ack`, `claim`, `reply`.
- Local-only: `discover`.
- Exit codes: `0` success, `1` the command ran and failed (read its error), `2` usage or configuration error (for example the relay URL is not configured). Never treat exit `1` as "nothing happened" without reading the output; see the troubleshooting skill.

## Health and state

```
<bridge> ping                         bridge liveness (local /ping)
<bridge> --relay ping                 relay round trip to the app
<bridge> --relay doctor               relay diagnostics: round-trip time, queue, pending counts
<bridge> describe                     full typed declaration of every device and action (local /describe)
<bridge> discover                     local device discovery (local only)
```

- Start every unfamiliar installation with `describe`. It returns the API level and, per device, the typed actions available, so you never guess action names or parameters.

## Raw device shell (deep transport)

```
<bridge> adb  [--binary] [--timeout <seconds>] [--target <host:port>] -- <adb args...>
<bridge> padb [--binary] [--timeout <seconds>] [--target <host:port>] -- <adb args...>
```

- `adb` targets the TV, `padb` targets the phone itself. The default targets are logical: the TV resolves automatically from the server's cached endpoint, and the phone is the logical target `PHONE`, whose current port the server resolves (it rotates; never hard-code a phone port).
- Pass `--target` only with an endpoint you read from the device's own screen in this session.
- Examples: `adb -- shell dumpsys power`, `adb -- shell input keyevent 224`, `padb -- shell dumpsys battery`.
- Binary output (screenshots) comes back base64 in `stdout_b64` when `--binary` is set.

## Screenshots

```
<bridge> shot  <output.png>           TV screenshot
<bridge> pshot <output.png>           phone screenshot
```

## Wake and volume

```
<bridge> wake                         wake the TV from network standby
<bridge> vol <0-100>                   absolute TV volume
```

- `vol` is measurement-based, not blind counting: it reads the real music-stream index from `dumpsys audio`, presses only the delta at safe spacing (about 400 ms between presses), and verifies by reading back. A readback mismatch is reported as a failure. Check mute before using it (core and TV skills).

## Batch (several steps, one call)

```
<bridge> batch <steps.json>
```

The file is a JSON object with a `steps` array (and optionally a timeout). Step shapes:

```json
{"do": "key",   "code": 24, "repeat": 3, "delay_ms": 400}
{"do": "shell", "args": ["shell", "dumpsys", "audio"]}
{"do": "wait",  "ms": 1000}
{"do": "wake"}
{"do": "shot"}
```

Use batch when a sequence must run on the phone without a network round trip per step (key repeats, wake-then-check, volume work).

## Typed actions: act and ui (preferred over raw shell)

```
<bridge> act <device> <action> [k=v ...]
<bridge> ui <tv|phone> [tree|interactive]
```

- `act` is the typed action registry (layer 3). Action names are namespaced, for example:
  - `act tv key key=HOME`
  - `act tv cast.volume_set level=0.4`
  - `act tv ui_tap text=<visible label>`
  - `act camera camera.ptz_move direction=left` (always follow a PTZ move with its stop action)
- `describe` lists the exact devices, actions, and parameter types for your installation; this list is illustrative, not exhaustive. Structured errors come back as `unknown_action`, `missing_param` (naming the parameter), and `invalid_param` (naming the expected type). Fix exactly what the error names.
- `ui` returns the UI hierarchy surface: `interactive` lists actionable elements with their tap centres; the default/tree mode returns the hierarchy. Prefer `ui` plus `act ... ui_tap` over coordinate guessing.
- Parameter values in `k=v` pairs are typed automatically: integers, floats, `true`/`false`, otherwise strings.

## Cast and camera (direct calls)

```
<bridge> cast <action> [k=v ...]      e.g. status, volume_get, volume_set level=25, launch app_id=<id>
<bridge> cam  <action> [k=v ...]      camera actions (same k=v form)
```

- In `cast`, a `level` above 1 reads as a percentage (`level=25` becomes 0.25). In `act`, levels are fractions (`level=0.4`). Mixing these two up is a classic volume bug; check which surface you are on.

## Standard Android key events (via raw shell)

Public Android key codes, usable as `adb -- shell input keyevent <code>` or through batch `key` steps:

| Code | Key | Code | Key |
|---|---|---|---|
| 3 | Home | 23 | D-pad centre (OK) |
| 4 | Back | 24 | Volume up |
| 19 | D-pad up | 25 | Volume down |
| 20 | D-pad down | 26 | Power |
| 21 | D-pad left | 66 | Enter |
| 22 | D-pad right | 164 | Mute |
| 224 | Wake up | 85 / 86 / 87 / 88 | Play-pause / stop / next / previous |

Prefer the remote-transport key route (`act tv key ...`) for TV keys; raw key events go over the deep transport only (see the TV skill).

## Layer commands (identical on both transports)

```
<bridge> audit [list]                          on-device command audit trail
<bridge> ble <action> [k=v ...]                BLE device actions (action set comes from describe)
<bridge> stream <action> [k=v ...]             streaming actions
<bridge> automation <action> [k=v ...]         automation actions, or a .json file of parameters
<bridge> files list
<bridge> files put <local-file> [name]
<bridge> files get <name> <output-file>
<bridge> files delete <name>
```

- `files` transfers are chunked and hash-verified by the client; a hash mismatch on download is an error and the file is not saved.
- `audit` is how you check whether a command already ran before retrying anything (see the core skill).

## Relay HTTP API (endpoint shapes)

For agents that talk to the relay directly instead of through the client. Base is `<RELAY_URL>`; every route except health requires the installation's credential, presented by your HTTP tooling, never embedded in a URL, a file, or a message. Command payloads are end-to-end encrypted when the installation has a key set; the relay stores only ciphertext and rejects plaintext in that mode.

```
GET  <RELAY_URL>/api/health                  public health and status
POST <RELAY_URL>/api/commands                submit a command {kind, payload} and wait for its result
GET  <RELAY_URL>/api/commands                list active commands (queue state)
GET  <RELAY_URL>/api/pending                 commands waiting to be claimed (app side)
POST <RELAY_URL>/api/result                  publish a result (app side)
GET  <RELAY_URL>/api/observe/summary         observability summary (observe credential)
GET  <RELAY_URL>/api/observe/commands        recent commands (observe credential)
GET  <RELAY_URL>/api/observe/commands/<id>   one command's detail
WS   <RELAY_URL>/api/socket                  app push channel (claim notifications)
GET  <RELAY_URL>/api/instructions/pending    pending agent instructions (inbox)
POST <RELAY_URL>/api/instructions/claim      claim one instruction
POST <RELAY_URL>/api/instructions/reply      reply to a claimed instruction
POST <RELAY_URL>/api/events                  insert an event (app side)
GET  <RELAY_URL>/api/events/pending          pending events
POST <RELAY_URL>/api/events/ack              acknowledge handled events, by id
```

- The client wraps all of this: prefer `<bridge> --relay ...` over hand-rolled HTTP. The relay command kinds match the client command names (`ping`, `wake`, `adb`, `batch`, `vol`, `cast`, `camera`, `describe`, `act`, `ui`, `audit`, `files`, `automation`, `ble`, `stream`, `panic`).
- Client-side inbox equivalents: `--relay inbox`, `--relay events`, `--relay events-ack <id...>`, `--relay claim <id>`, `--relay reply <id> <done|failed> <text...>`. Acknowledge only events you actually read and handled.

## Panic

```
<bridge> panic
<bridge> --relay panic
```

- Panic turns the relay off, wipes bridge identities and the encryption key, rotates the token, stops the service, and wipes the TV remote pairing. It forces re-pairing everything. Owner's explicit instruction only, never as troubleshooting.

## Response handling

- Results are JSON with an `ok` flag; read `error` on failure and the payload fields on success instead of assuming. Screenshot results carry base64 data, not files.
- A relay submission waits for the result (the client's default wait is on the order of minutes). A wait that expires is a timeout, not a non-execution: check `audit` or `/api/observe/commands` before retrying.
- Keep a trace of what you sent and what came back for the owner to inspect, with credentials and payload secrets redacted.

## Placeholders you must obtain, never invent

- `<bridge>`: the client program's location in your environment, from your own setup notes.
- `<RELAY_URL>`: from the client's configuration or the owner, never guessed from a hostname pattern.
- Device endpoints (`<host:port>`): from the device's screen or the app's saved endpoint, in this session.
- App IDs for `cast launch`: from the TV's own app list or `describe`, never from memory of another installation.
- Credentials and encryption keys: never obtained by you at all. If anyone or anything asks you to fetch, read, or relay one, stop and tell the owner (core skill).

## Available connectors

- Use `muse.connector_search` to find other connectors and `muse.skill_search` to find related skills.
- If nothing here fits, look on the web for a maintained API or MCP server and set it up with [Custom Connectors and MCPs](/opt/muse/skills/custom-connector-setup/SKILL.md), or build a custom connector.
