# Agent setup for the cloud relay

This guide takes an AI agent from nothing to a working relay
connection: the bridge configured, the agent holding its own copies
of the credentials, and the event channel verified end to end. It
covers the relay path only. Driving the bridge (commands, the
instruction inbox, the direct connection) is covered by
[AGENT-OPERATIONS.md](AGENT-OPERATIONS.md); consuming the bridge's
events is covered by
[AGENT-EVENT-POLLING.md](AGENT-EVENT-POLLING.md), with a runnable
poller in `examples/event_poller.py`.

The owner's own walkthrough, including deploying the relay and
the mesh-VPN route, is [USER-SETUP.md](USER-SETUP.md); this guide
is the agent-side twin of the same setup.

## What you need

- Bifröst installed on the phone and the bridge started (see
  Part 0 of [USER-SETUP.md](USER-SETUP.md)).
- A deployed cloud relay (the relay is a separate small service;
  the app and the agent both meet there, so neither needs an
  inbound path to the other).
- Three values from your deployment. All three also live in the
  app, on the **Relay** tab:

| Value | Notes |
| ----- | ----- |
| Relay URL | The relay's base URL, as saved in the app. |
| Relay token | Sent as the `X-Relay-Token` header on every relay call. |
| E2E key | Base64-encoded 32 bytes. Encrypts commands, results, instructions and event payloads; the relay never sees it. |

## Step 1: Point the app at the relay

In the app's Relay tab, enter the relay URL, the relay token and
the E2E key, then start the bridge. Confirm the deployment is alive
with the relay's public health endpoint, which needs no token:

```bash
curl -s https://<your-relay>/api/health
# {"ok":true, ...} means the relay is up.
```

## Step 2: Give the agent its own copies

The agent needs the same three values, as its own configuration,
not typed into a chat or committed anywhere:

```bash
export BIFROST_RELAY_URL="https://<your-relay>"
export BIFROST_RELAY_TOKEN="<relay token>"
export BIFROST_RELAY_KEY_FILE="/path/to/relay-key"   # base64 key file
```

Files holding the token or the key belong under owner-only
permissions (`chmod 600`). Whoever holds these two secrets can
drive the bridge and read its events; treat them like passwords.

## Step 3: Verify authentication

```bash
curl -s https://<your-relay>/api/events/pending \
  -H "X-Relay-Token: $BIFROST_RELAY_TOKEN"
```

`{"ok": true, "count": 0, "events": []}` is a pass: the token
works and no events are waiting. A 401 means the token does not
match the relay's.

## Step 4: Verify decryption end to end

Event payloads are always encrypted, so a working token is only
half the proof. Generate an event and watch the reference poller
decrypt it:

1. In the app, stop and start the bridge service (it emits a
   `bridge.service_started` event), or wait for any device event.
2. Run the poller once, in dry-run mode so nothing is consumed:

```bash
python3 examples/event_poller.py --once --dry-run
# event <id>: type=bridge.service_started device=bridge at=...
# handled 1 event(s)
```

Seeing the decrypted `type` means the agent's key matches the
app's. If the poller reports that the payload did not decrypt,
the keys differ (see Troubleshooting).

## Step 5: Choose how the poller runs

Exactly **one** event consumer may run against a relay: event
acks are global, so two consumers race and steal each other's
events. Pick one trigger and stay with it:

- **Long-running loop:** run `event_poller.py` as a service or in
  a session that stays up. It polls every 10 seconds and backs
  off on errors.
- **Scheduler one-shot:** run `event_poller.py --once` from cron,
  a systemd timer, or an equivalent scheduler.
- **Agent runtime hook:** if the agent's runtime supports hooks
  or watchers, let it poll the pending endpoint and wake the
  agent only when events exist, then hand the agent the decrypted
  events to act on.

Whichever trigger you choose, the rule from the polling guide
applies: the agent acknowledges only what it actually handled.

## No relay? The direct connection

If the agent runs on the same network as the phone, or both are
joined by a mesh VPN, it can skip the relay and talk to the bridge
directly at `http://<phone-ip>:8377`, with the bridge token (Status
tab in the app) as the `X-Bridge-Token` header; [AGENT-OPERATIONS.md](AGENT-OPERATIONS.md)
shows the calls. In that case the agent asks the user for
the phone's address and the bridge token instead of the relay
values, and skips Steps 1 to 4. One honest limit: the event channel
runs through the relay, so a direct-only setup can send commands
but has no event stream to poll. Add a relay when the agent needs
to hear the bridge speak first.

## Troubleshooting

| Symptom | Likely cause and fix |
| ------- | -------------------- |
| `401` from the relay | The token does not match. Compare the agent's copy with the app's Relay tab and the relay deployment's configured token. |
| Payloads do not decrypt | The agent's E2E key differs from the app's, or the key does not decode to exactly 32 bytes. Re-copy it from the app's Relay tab. |
| No events ever arrive | The bridge service is stopped, or the app points at a different relay URL than the agent. Check the app's Relay tab and `/api/health`. |
| The same event appears twice | Normal. Delivery is at-least-once; dedupe by event id and ack after handling. |
| Pending count grows steadily | The consumer is down or not acking. Check the poller before anything else; the queue is bounded and old events are dropped when it fills. |

## Verify encrypted commands end to end

Event decryption alone does not prove command submission and result
retrieval. With the bridge running and Step 2 values configured, run
this read-only `describe` test. It requires Python 3 and `cryptography`
(`python3 -m pip install cryptography`). Keep credentials private; do
not paste them into chat, commit them or log request headers.

```bash
python3 - <<'PY'
import base64
import json
import os
import secrets
import time
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

base = os.environ['BIFROST_RELAY_URL'].rstrip('/')
token = os.environ['BIFROST_RELAY_TOKEN']
key = base64.b64decode(
    Path(os.environ['BIFROST_RELAY_KEY_FILE']).read_text().strip(),
    validate=True,
)
if len(key) != 32:
    raise ValueError('E2E key must decode to 32 bytes')
aes = AESGCM(key)

def call(path, body=None):
    data = None if body is None else json.dumps(body).encode()
    headers = {'X-Relay-Token': token}
    if data is not None:
        headers['Content-Type'] = 'application/json'
    request = Request(base + path, data=data, headers=headers)
    with urlopen(request, timeout=15) as response:
        result = json.load(response)
    if not result.get('ok'):
        raise RuntimeError('Relay reported an error: ' + str(result.get('error')))
    return result

nonce = secrets.token_bytes(12)
plaintext = json.dumps({'kind': 'describe'}).encode()
ct = aes.encrypt(nonce, plaintext, None)
envelope = {
    'v': 1,
    'nonce': base64.b64encode(nonce).decode(),
    'ct': base64.b64encode(ct).decode(),
}
# The relay expects the envelope in top-level `enc`, not `payload`.
command_id = call('/api/commands', {'enc': envelope})['id']
deadline = time.monotonic() + 60
while time.monotonic() < deadline:
    result = call('/api/command?' + urlencode({'id': command_id}))
    if result.get('status') == 'done':
        enc = result['result']['enc']
        decoded = aes.decrypt(base64.b64decode(enc['nonce']),
                              base64.b64decode(enc['ct']), None)
        reply = json.loads(decoded)
        if not reply.get('ok'):
            raise RuntimeError('Bridge reported an error: ' + str(reply.get('error')))
        print('Encrypted describe succeeded; devices:', len(reply.get('devices', [])))
        break
    time.sleep(2)
else:
    raise TimeoutError('Command did not complete within 60 seconds')
PY
```

A relay `ok` with an id means **queued**, not executed. A `done` status
with a successfully decrypted, `ok` response verifies the bridge round
trip. Keep the full registry private: it can contain device names,
addresses and activity. If the command stays pending, check that the
bridge is running and connected to this relay. If the relay reports
`unknown kind`, check the deployed relay's API contract and version:
for E2E, encrypt the complete command and send `{"enc": <envelope>}`;
never fall back to plaintext when E2E is enabled. Code, deployment and
docs should be updated together; a repository push is not proof of a
deployment.

## BLE example: discover before writing

For an explicitly authorized BLE action, first use encrypted `describe`
to find the paired device, then send `ble` commands through the same
E2E command/result flow above. These are **plaintext command objects
before encryption**, not bodies to submit directly to the relay:

```json
{"kind":"ble","action":"connect","device":"<paired device name>"}
{"kind":"ble","action":"services"}
{"kind":"ble","action":"write","device":"<paired device name>","service":"<service-uuid>","characteristic":"<characteristic-uuid>","value_hex":"<documented hex bytes>","write_type":"no_response"}
```

Copy full hyphenated UUIDs from the `services` response and use
`value_hex` for hex bytes; do not guess a vendor protocol. Select
`no_response` only when the characteristic supports it and the device's
protocol calls for it. A successful no-response write confirms the bridge
started the write, not that the device changed state; verify separately.
The `describe` example is read-only, but a BLE write can change a real
device. Do not perform one without the owner's authorization.

## Event polling is a separate deployment decision

The command-result polling in the test above is not event consumption.
Likewise, the Step 4 dry run only checks decryption; it does not set up a
persistent poller and does not acknowledge events. If ongoing events are
wanted, choose and actually configure one of the triggers in Step 5,
verify it is running, and report its cadence and owner. Do not claim an
event consumer is active merely because setup or a one-shot test passed.
Use exactly one consumer per relay: ACKs are global. Reading pending events
does not consume them; process first, ACK only completed event IDs, and
handle duplicate delivery. The pending queue is bounded and old events
may be dropped when full. See [AGENT-EVENT-POLLING.md](AGENT-EVENT-POLLING.md).
