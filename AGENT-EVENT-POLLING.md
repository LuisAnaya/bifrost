# Agent event polling

Bifröst has three agent-facing channels. Commands are request/response:
the agent asks, the bridge answers. The instruction inbox is the same
shape in the other direction: someone posts, an agent claims and
replies. **Events are the third shape: the bridge speaks first.** The
service starting, a linked device dropping or recovering, presence
changing, a camera seeing motion, media starting on the TV: each is an
event the app queues to the relay for whichever agent consumes them.

An agent that only sends commands never hears any of it. A setup
prompt can state what an agent should *do* with an event, but no
prompt creates the mechanism that *delivers* events to an agent that
is not already running. That mechanism is a poller: something that
asks the relay for pending events on an interval, wakes the agent
with what it finds, and acknowledges what the agent handled. This
document describes that pattern; `examples/event_poller.py` is a
runnable reference implementation.

## The channel

```
GET  /api/events/pending?limit=<n>     header: X-Relay-Token: <token>
-> { "ok": true, "count": n,
     "events": [ { "id": "...", "created_at": "...", "agent": null,
                   "payload_enc": <ENVELOPE> }, ... ] }   (oldest first)

POST /api/events/ack                   header: X-Relay-Token: <token>
     body: { "ids": ["<event id>", ...] }        (at most 100 per call)
-> { "ok": true, "acked": <count newly acked> }
```

`limit` defaults to 50 and is capped at 200. `payload_enc` is the
standard end-to-end envelope used everywhere on the relay,
`{"v": 1, "nonce": "<base64>", "ct": "<base64>"}` (AES-256-GCM, key =
the deployment's base64-decoded E2E key, fresh 12-byte nonce per
message). The relay stores only ciphertext; it can see that an event
exists, never what it says.

A decrypted event payload is JSON:

```json
{ "v": 1, "type": "link.diagnostic", "at": 1766000000000,
  "device": "tv", "data": { } }
```

`type` is a dotted name (`bridge.service_started`,
`presence.changed`, `activity.media`, `camera.motion`, `ble.value`,
and others), `at` is epoch milliseconds, and `device` and `data` are
optional and type-specific.

## Delivery semantics

- **Reading does not consume.** `GET /api/events/pending` is a peek.
  An event stays pending until someone acks its id. Delivery is
  therefore **at-least-once**: a crash between reading and acking
  re-delivers, never loses.
- **Acks are explicit, idempotent, and safe to retry.** Acking an
  unknown or already-acked id is a no-op.
- **The pending queue is bounded.** A relay retains a limited number
  of pending events and drops the oldest when full, so a consumer
  that stays down for a long time can miss old events. Events are a
  live signal, not an archive.

## The discipline

1. **Process first, ack after.** Ack exactly the ids your handler
   completed. Anything unhandled, failed, or undecryptable stays
   unacked and comes back on the next poll, visible instead of
   silently dropped.
2. **Expect duplicates.** At-least-once means the same id can be
   delivered twice (for example when an ack is lost). Dedupe by id,
   and make handlers idempotent where an event could repeat an
   action.
3. **Dispatch on `type`.** Keep one small handler per event type
   instead of a single growing conditional; types you do not care
   about can be acked immediately, which is also how a consumer
   keeps the queue drained.
4. **Back off on errors.** A failed fetch retries with growing
   delays (the reference doubles up to five minutes) instead of
   hammering the relay.

## One consumer per relay

Acks are global: there is one pending queue, and an ack from any
consumer removes the event for everyone. Two pollers on the same
relay race each other, and whichever acks first takes the event.
**Run exactly one event consumer per relay.** Per-agent event
routing is not part of the current relay.

## How it runs

The pattern is the same in every runtime; only the trigger differs.

| Trigger | When it fits |
| ------- | ------------ |
| The reference script as a long-running loop | A machine that is always on; simplest thing that works. |
| The script with `--once` under cron, a systemd timer, or a task scheduler | You want the operating system, not a process, to own the cadence. |
| A hook or watcher in the agent's own runtime that polls and wakes the agent only when the queue is non-empty | The agent itself sleeps between events and should not burn attention on empty polls. |

The reference interval is **10 seconds**: short enough that a
device event feels live, long enough that an idle relay is not
being pestered. What an agent *does* with an event is that agent's
own policy and belongs in its instructions, not in the poller; the
poller's whole job is delivery.

## Security notes

- The relay token and the E2E key are secrets. Give the poller its
  own copies through environment variables or files with owner-only
  permissions, and never commit a filled-in configuration.
- Treat decrypted event contents as device telemetry: they describe
  what the user's devices are doing. Handle and retain them under
  the same rules as any other private data of the deployment.
