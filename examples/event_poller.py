#!/usr/bin/env python3
"""Reference event poller for a Bifröst cloud relay.

Polls the relay's event channel, decrypts each event payload locally,
hands events to `handle_event`, and acknowledges only the events that
were handled. Delivery is at-least-once: reading does not consume, the
ack does, so a crash between handling and acking re-delivers instead
of losing the event. See AGENT-EVENT-POLLING.md for the full pattern
and AGENT-SETUP.md for first-time setup.

Configuration (environment variables):
  BIFROST_RELAY_URL        Relay base URL, e.g. https://relay.example.com
  BIFROST_RELAY_TOKEN      Relay token (or BIFROST_RELAY_TOKEN_FILE)
  BIFROST_RELAY_KEY_FILE   File holding the base64 E2E key (32 bytes)
                           (or BIFROST_RELAY_KEY_B64 with the key itself)

Requires Python 3.9+ and the `cryptography` package (for AES-256-GCM).

Usage:
  event_poller.py              Poll forever (10 s interval by default)
  event_poller.py --once       One poll pass, then exit
  event_poller.py --dry-run    Fetch and decrypt, but never ack
"""

import argparse
import base64
import json
import os
import sys
import time
import urllib.request

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError:
    AESGCM = None


def _read_secret(name, file_name):
    value = os.environ.get(name)
    if value:
        return value.strip()
    path = os.environ.get(file_name)
    if path:
        with open(path) as f:
            return f.read().strip()
    return None


class Relay:
    def __init__(self):
        self.url = (os.environ.get("BIFROST_RELAY_URL") or "").rstrip("/")
        self.token = _read_secret("BIFROST_RELAY_TOKEN",
                                  "BIFROST_RELAY_TOKEN_FILE")
        if not self.url or not self.token:
            sys.exit("Set BIFROST_RELAY_URL and BIFROST_RELAY_TOKEN "
                     "(or BIFROST_RELAY_TOKEN_FILE).")
        key_b64 = _read_secret("BIFROST_RELAY_KEY_B64",
                               "BIFROST_RELAY_KEY_FILE")
        self.key = None
        if key_b64:
            raw = base64.b64decode(key_b64)
            if len(raw) != 32:
                sys.exit("The E2E key must decode to exactly 32 bytes.")
            self.key = raw

    def request(self, path, payload=None):
        data = None
        headers = {"X-Relay-Token": self.token}
        if payload is not None:
            data = json.dumps(payload).encode()
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(self.url + path, data=data,
                                     headers=headers)
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode())

    def pending(self, limit=50):
        resp = self.request(f"/api/events/pending?limit={limit}")
        return resp.get("events", [])

    def ack(self, ids):
        # The relay accepts at most 100 ids per ack; chunk to be safe.
        for i in range(0, len(ids), 100):
            self.request("/api/events/ack", {"ids": ids[i:i + 100]})

    def decrypt(self, envelope):
        """Decrypt a {v, nonce, ct} AES-256-GCM envelope to text."""
        if self.key is None or AESGCM is None:
            return None
        if not isinstance(envelope, dict):
            return None
        try:
            pt = AESGCM(self.key).decrypt(
                base64.b64decode(envelope["nonce"]),
                base64.b64decode(envelope["ct"]), None)
            return pt.decode()
        except Exception:
            return None


def handle_event(event, meta):
    """Handle one decrypted event. Replace this with your own policy.

    `event` is the decrypted payload: {"v": 1, "type": "...",
    "at": <epoch ms>, "device": "...", "data": {...}} (`device` and
    `data` are optional). `meta` carries the relay-side fields
    (id, created_at, agent).

    Return True when the event is fully handled and may be acked.
    Return False (or raise) to leave it unacked; it will be delivered
    again on the next poll.
    """
    print(f"event {meta['id']}: type={event.get('type')} "
          f"device={event.get('device')} at={event.get('at')}")
    return True


def poll_once(relay, dry_run=False, limit=50, seen=None):
    """One fetch/handle/ack pass. Returns the number handled."""
    seen = seen if seen is not None else set()
    handled_ids = []
    for item in relay.pending(limit):
        eid = item.get("id")
        if not eid or eid in seen:
            continue
        text = relay.decrypt(item.get("payload_enc"))
        event = None
        if text:
            try:
                event = json.loads(text)
            except ValueError:
                event = None
        if event is None:
            # Undecryptable or malformed: never ack it. It stays
            # pending and visible instead of being silently dropped.
            print(f"event {eid}: payload did not decrypt; left pending",
                  file=sys.stderr)
            continue
        meta = {"id": eid, "created_at": item.get("created_at"),
                "agent": item.get("agent")}
        try:
            ok = handle_event(event, meta)
        except Exception as e:
            print(f"event {eid}: handler failed: {e}", file=sys.stderr)
            ok = False
        if ok:
            seen.add(eid)
            handled_ids.append(eid)
    if handled_ids and not dry_run:
        relay.ack(handled_ids)
    return len(handled_ids)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--once", action="store_true",
                    help="run one poll pass and exit")
    ap.add_argument("--dry-run", action="store_true",
                    help="fetch and decrypt, but never ack")
    ap.add_argument("--interval", type=float, default=10.0,
                    help="seconds between polls (default 10)")
    ap.add_argument("--limit", type=int, default=50,
                    help="max events per fetch (default 50, max 200)")
    args = ap.parse_args()

    if AESGCM is None:
        sys.exit("The `cryptography` package is required "
                 "(pip install cryptography).")
    relay = Relay()
    if relay.key is None:
        sys.exit("No E2E key configured: set BIFROST_RELAY_KEY_FILE "
                 "or BIFROST_RELAY_KEY_B64. Event payloads are always "
                 "encrypted, so there is nothing to read without it.")

    if args.once:
        n = poll_once(relay, dry_run=args.dry_run, limit=args.limit)
        print(f"handled {n} event(s)")
        return

    seen = set()
    failures = 0
    while True:
        try:
            poll_once(relay, dry_run=args.dry_run, limit=args.limit,
                      seen=seen)
            failures = 0
            time.sleep(args.interval)
        except KeyboardInterrupt:
            return
        except Exception as e:
            failures += 1
            wait = min(args.interval * (2 ** failures), 300)
            print(f"poll failed ({e}); retrying in {wait:.0f}s",
                  file=sys.stderr)
            time.sleep(wait)


if __name__ == "__main__":
    main()
