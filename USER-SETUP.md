# Set up Bifröst, step by step (for the owner)

This is the human walkthrough: everything **you** do, in order, from
installing the app to handing your agent a working connection. The
agent has its own guides ([AGENT-SETUP.md](AGENT-SETUP.md) and the
bootstrap prompt in the [README](README.md)); this one is yours.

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
2. Hand your agent the bootstrap prompt (README, Agent setup,
   Guided setup). When it asks, give it:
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
3. Hand your agent the bootstrap prompt. When it asks, give it:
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
6. **Hand off.** Give your agent the bootstrap prompt. When it
   asks, give it the same three values: relay URL, relay token,
   E2E key. It verifies each stage as it goes (health, then
   authentication, then decryption) and tells you when it is
   connected, including how bridge events will reach it.

## After any route: what your agent may ask you

Only the values for your route, one at a time: the phone's address
and the bridge token (routes 1 and 2), or the relay URL, token and
E2E key (route 3). Each lives in the app: the bridge token on the
Status tab, the relay values on the Relay tab. Treat all of them as
passwords. An agent that asks you to paste a secret anywhere public,
or to change a setting before checking its guides, is off script;
the setup needs no other changes on the phone.

If something does not work, the [README](README.md)'s
Troubleshooting table covers the common failures, and the agent's
guides carry their own. The most useful thing you can give a stuck
agent is the exact message it reported and which step it stopped
at.
