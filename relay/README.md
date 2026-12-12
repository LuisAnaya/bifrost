# Bifröst relay

The optional cloud relay lets the agent reach the bridge on **any internet
connection** (mobile data included), with no VPN and no inbound path to the
phone. The app dials out and polls for commands; the agent enqueues
commands and polls for results. At home the local HTTP server remains the
fast path; the relay is the away path.

```
agent --POST /api/commands--> relay (queue) <--GET /api/pending-- phone
agent <--GET /api/command---- relay (result) --POST /api/result--> phone
```

## Endpoints

| Route | Who | What |
| ----- | --- | ---- |
| `POST /api/commands` | agent | Enqueue `{ kind, target, args, binary, timeout_ms }`, returns `{ id }`. Kinds: `adb`, `wake`, `ping`, `panic`. With end-to-end encryption the body is an opaque `{ enc }` envelope instead and the kind is stored as `enc`. |
| `GET /api/command?id=` | agent | Poll: `{ status: pending \| claimed \| done, result? }`. |
| `GET /api/pending` | phone | Claim the oldest pending command (200) or 204 when idle. |
| `POST /api/result?id=` | phone | Deliver the bridge result JSON verbatim. |
| `GET /api/health` | anyone | Liveness and store mode. No auth. |
| `POST /api/instructions` | app | Post an instruction `{ enc }` (always an E2E envelope; plaintext bodies are refused), returns `{ id }`. |
| `GET /api/instructions` | app | The app's instructions with status and reply envelopes, newest first. |
| `GET /api/instructions/pending` | agent | Pending instructions: `{ count, instructions: [{ id, created_at, agent, payload_enc }] }`. |
| `POST /api/instructions/claim` | agent | `{ id, agent }`: first claimer wins (409 when no longer pending); the agent is recorded. |
| `POST /api/instructions/reply` | agent | `{ id, agent, enc, outcome: done \| failed }`: stores the reply envelope on a claimed instruction. |

## Agent instruction inbox (Phase 1)

Instructions are a second resource beside commands, in a Neon table
`instructions` created lazily like `relay_commands`. The user dictates or
types an instruction in the app; it travels as an AES-256-GCM envelope
(plaintext JSON `{"text": "..."}`) to whichever agent holds the relay
token. The agent lists pending instructions, claims one (first claim
wins), executes it and posts an encrypted reply (`{"text": "..."}`) with
outcome `done` or `failed`. The app merges statuses, decrypts replies
locally and reads them aloud (TTS) or notifies, per its settings.

The `agent` column exists from day one (default `primary`) and is set on
claim and on reply, so every instruction stays attributable; Phase 1 has
a single agent and per-agent tokens are a later phase. Finished
instructions are deleted 7 days after the reply (lazy cleanup on insert).

## Auth

One user, one phone. Both sides send the bridge token in the
`X-Relay-Token` header. The relay stores only its SHA-256 hash in
`RELAY_TOKEN_HASH` and compares hashes in constant time, so the token
itself never exists on the relay.

Since app 1.2.0, commands and results are end-to-end encrypted
(AES-256-GCM envelopes) with a key shared only by the app and the agent's
client; the relay stores ciphertext only. `panic` is the deliberate
exception: it is sent in plaintext so it also works in Direct Boot
locked mode, and a forged panic can only cost availability.

## Storage

Commands live in a Neon Postgres table `relay_commands`, created lazily on
first use. The relay talks to Neon over its HTTP SQL endpoint, so there
are **zero npm dependencies**. Finished commands are deleted an hour after
completion (lazy cleanup on insert). When `DATABASE_URL` is unset the
relay falls back to an in-memory store for local development only; that
mode is never correct in production.

Oversized screenshots: Vercel caps request bodies at about 4.5 MB, so the
app transcodes a screenshot to a 1080-wide JPEG before uploading it when
the base64 PNG would exceed ~3 MB, and flags it with
`stdout_format: "jpeg"`.

## Deploy (Vercel)

1. Create a Vercel project from this repo with **Root Directory** set to
   `relay/`.
2. Add a Neon store to the project (Vercel dashboard: Storage → Neon).
   The integration sets `DATABASE_URL` automatically.
3. Add the environment variable `RELAY_TOKEN_HASH`: the SHA-256 hex of the
   bridge token shown in the app
   (`printf %s "<token>" | sha256sum`).
4. Deploy. In the app: Cloud Relay card → paste the deployment URL → Save
   → Enable relay. On the agent side, point `bridge.py --relay` at the
   same URL.

## Local smoke test

```
RELAY_TOKEN_HASH=<sha256 hex of a test token> node dev-server.js 8378
```

`dev-server.js` mounts the same handlers Vercel serves, backed by the
in-memory store.
