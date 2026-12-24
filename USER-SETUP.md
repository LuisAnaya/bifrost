# Set up Bifröst, step by step (for the owner)

This is the human walkthrough: everything **you** do, in order, from
installing the app to handing your agent a working connection. The agent has its own guides (start with
[AGENT-SETUP.md](AGENT-SETUP.md)); the prompt you hand it is in
*The handoff*, below. This guide is yours.

You will pick one of three routes for how the agent reaches the
phone. Everything in Part 0 is common to all three.

| Route | Pick it when | What carries the connection |
| ----- | ------------ | --------------------------- |
| **1. Same network** | The agent runs on a computer on your home Wi-Fi | Your LAN, nothing else |
| **2. Mesh VPN (Tailscale)** | The agent is remote, or runs in a sandbox or VM with no route to your home | A private VPN only you and your machines join |
| **3. Cloud relay** | There is no network path to the phone at all, or the phone must work on mobile data | A small relay service you deploy; the phone dials out to it |

## Part 0: Install, pair, start (every route)

1. **Install the app.** Download the APK from
   [RELEASES.md](RELEASES.md) and install it (your phone will ask
   once to allow installs from your browser or files app). Later
   updates arrive inside the app, under More, Check for updates.
2. **Pair your phone** (once). On the same phone: Settings,
   Developer options, **Wireless debugging**, *Pair device with
   pairing code*, and leave that dialog open. In Bifröst, tap
   *Pair a device*, choose target **Phone**, enter the pairing port
   and the 6-digit code from the dialog, and tap **Pair device**.
   The app connects and runs a self-test on its own.
3. **Pair your TV** (optional, once). The same flow on the TV's own
   Wireless debugging screen, with target **TV** in Bifröst.
4. **Start the bridge.** In the Server card, tap **Start**. The
   bridge now answers on your phone's network addresses, port 8377.
5. **Know where your bridge token lives.** Status tab, *Bridge
   token*: tap **Show**, then **Copy token**. Every route ends with
   your agent asking you for one or two values; this is one of them,
   and it is a secret: share it only with your own agent.

Pairing survives reboots and wireless-debugging toggles. Only the
connect port rotates, and the app rediscovers it; you pair again
only if you revoke the pairing on the device or factory-reset it.

## Route 1: Same network

Your agent runs on a machine joined to your home Wi-Fi.

1. Find the phone's address on your network: your router's client
   list, or the phone's Wi-Fi settings, show its IP (it looks like
   `192.168.1.20`).
2. Hand your agent the prompt from *The handoff* below.
   When it asks, give it:
   - the phone's address, and
   - the bridge token from Part 0.
3. Done. If the agent later reports the bridge unreachable, check
   that the phone is on the Wi-Fi and the bridge is started; those
   are the two usual causes.

## Route 2: Mesh VPN (Tailscale)

Your agent machine is somewhere else, or sealed inside a sandbox
whose only way out is a tunnel. A mesh VPN gives the phone and the
agent machine private addresses that find each other anywhere.
Tailscale is the reference; ZeroTier, or a self-hosted
WireGuard/Headscale, work exactly the same.

1. Install **Tailscale** on the phone and on the agent machine, and
   sign both into the same account (the same tailnet).
2. On the phone, open Tailscale and note the phone's Tailscale
   address: a `100.x.y.z` IP shown next to the phone's name. Leave
   Tailscale connected on the phone.
3. Hand your agent the prompt from *The handoff* below.
   When it asks, give it:
   - the phone's Tailscale address, and
   - the bridge token from Part 0.
4. Done. On this route, "the bridge seems dead" almost always means
   the VPN dropped on one side; check Tailscale first.

## Route 3: Cloud relay

No inbound path to the phone exists, or you want the phone
reachable on mobile data too. The phone dials out to a small relay
service and the agent meets it there; nothing needs a route *to*
the phone.

The relay is a separate component from this app. The reference
implementation lives in the `bifrost-relay-service` repository and
deploys to Vercel in minutes; any host that runs it and gives it a
Postgres database works.

1. **Deploy the relay.** Deploy the relay service (on Vercel:
   import the repository, it deploys from its root). Create a
   Postgres database (Neon's free tier is the reference) and set
   its connection string as the relay's `DATABASE_URL` environment
   variable. Without a database the relay still runs, on an
   in-memory store, but its queues are lost on every restart, so
   treat that as trying it out, not deploying it.
2. **Choose the relay token.** Pick a long random string; this is
   the password both the app and your agent present to the relay.
   On any computer: `openssl rand -hex 32` gives you one. The relay
   never stores the token itself, only its SHA-256 hash: compute
   `printf %s "<token>" | sha256sum` and set the result as the
   relay's `RELAY_TOKEN_HASH` environment variable. Redeploy so the
   variables take effect.
3. **Generate the E2E key.** `openssl rand -base64 32`. This key
   encrypts commands, results, instructions and events end to end;
   the relay never sees it.
4. **Point the app at the relay.** In Bifröst's **Relay** tab,
   enter the relay URL (for example `https://your-relay.vercel.app`),
   the relay token from step 2, and the E2E key from step 3. Keep
   the bridge started.
5. **Check the relay answers.** Open `https://<your-relay>/api/health`
   in any browser; it should answer that it is up.
6. **Hand off.** Give your agent the prompt from *The handoff*
   below. When it asks, give it the same three values: relay URL,
   relay token, E2E key. It verifies each stage as it goes (health, then
   authentication, then decryption) and tells you when it is
   connected, including how bridge events will reach it.

## The handoff: give your agent this prompt

Whichever route you took, the handoff is the same single
step: copy the block below, exactly as written, into your
agent's instructions or your first message to it. It
contains no secrets and never changes; the agent follows
the setup guide it points to and asks you for your route's
values as it needs them.

```text
You are going to connect to Bifröst, an Android app that hosts an ADB
bridge on my phone, so you can operate it on my behalf.

Do not improvise the setup. Follow the setup guide in the Bifröst
repository, AGENT-SETUP.md, step by step:
https://github.com/LuisAnaya/bifrost/blob/main/AGENT-SETUP.md

How to work through it:
- Ask me for each value the guide needs (the relay URL, the relay
  token and the E2E key, or, for a direct connection, the phone's
  address and the bridge token), one at a time and only when the
  guide reaches the step that needs it. I will copy each value from
  the app as you ask.
- Store every secret in your own configuration with owner-only
  permissions. Never print a secret back to me, write one into a
  project file, or commit one anywhere.
- Run each verification the guide describes (relay health, token
  authentication, end-to-end decryption) and do not move to the next
  step until the current one passes. If a step fails, work through
  the guide's troubleshooting table before asking me to change
  anything in the app.
- When the connection works, read AGENT-OPERATIONS.md in the repository for the command
  and instruction-inbox APIs, and AGENT-EVENT-POLLING.md for how
  bridge events reach you. Then tell me, briefly: how you are
  connected, what you verified, and how events will be delivered.
```

## After any route: what your agent may ask you

Only the values for your route, one at a time: the phone's address
and the bridge token (routes 1 and 2), or the relay URL, token and
E2E key (route 3). Each lives in the app: the bridge token on the
Status tab, the relay values on the Relay tab. Treat all of them as
passwords. An agent that asks you to paste a secret anywhere public,
or to change a setting before checking its guides, is off script;
the setup needs no other changes on the phone.

If something does not work, the Troubleshooting section below
covers the common failures, and the agent's guides carry
their own. The most useful thing you can give a stuck
agent is the exact message it reported and which step it stopped
at.

## Troubleshooting

| Symptom | Likely cause and fix |
| ------- | -------------------- |
| Bridge unreachable from the agent | VPN disconnected on the phone (check Tailscale), or the server is stopped (open Bifröst, tap Start). A dead port and a live-but-wrong-token request behave differently: wrong token returns `403 {"ok":false,"error":"bad token"}`. |
| `Pair failed: SSLException ... exportKeyingMaterial` | Platform Conscrypt on Android 17 removed the internal API the pairing protocol needs. Bifröst bundles Conscrypt for this; if you see the error, the build is missing it. |
| Phone target not found | Wireless debugging is off, or its connect port rotated and auto-discovery was filtered (some vendors filter multicast). Type the current port from the Wireless debugging screen into the Phone connect port field once. |
| TV not found at cached endpoint | TV is in deep standby with its network off (set its energy mode to the always-connected option), or its endpoint changed. The TV does not advertise mDNS and its connect port can change on reboot; the bridge re-discovers the port automatically by scanning the TV's last known address and verifying the device model, so give it a minute, and re-check the address on the TV's Wireless debugging screen if it stays unresolved. |
| Server will not start | Port 8377 is already bound, e.g. the retired Termux server is still running. Stop it (`bridge-ctl stop` in Termux) and start Bifröst again. |
| Connections drop when the phone idles | Exclude Bifröst from battery optimization. The service already holds a wake lock; aggressive vendor power saving can still kill it. |
| Everything worked, then the phone screen/network glitched after a DeX session | Known environmental quirk of the reference setup: when a USB-C dock/DeX display disconnects, the phone can briefly lose its network (wireless debugging shows "IP address & Port: unavailable") and the VPN drops. Reconnect Wi-Fi and the VPN; the bridge recovers on its own. |
