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
