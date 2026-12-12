// Shared helpers: token auth and JSON responses.
//
// Auth model: one user, one phone. Both the agent client and the phone
// present the bridge token in the X-Relay-Token header. The relay stores
// only its SHA-256 hash (env RELAY_TOKEN_HASH) and compares hashes in
// constant time, so the token itself never exists on the relay.

const crypto = require("node:crypto");

function tokenOk(req) {
  const expected = process.env.RELAY_TOKEN_HASH || "";
  const presented = req.headers["x-relay-token"] || "";
  if (!expected || !presented) return false;
  const presentedHash = crypto
    .createHash("sha256")
    .update(String(presented))
    .digest("hex");
  const a = Buffer.from(presentedHash);
  const b = Buffer.from(expected);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.statusCode = status;
  res.setHeader("Content-Type", "application/json");
  res.end(body);
}

async function readJsonBody(req, maxBytes = 8 * 1024 * 1024) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) throw new Error("body too large");
    chunks.push(chunk);
  }
  if (!chunks.length) return {};
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

function requireAuth(req, res) {
  if (tokenOk(req)) return true;
  sendJson(res, 401, { ok: false, error: "unauthorized" });
  return false;
}

// An E2E envelope as produced by the app's AES-256-GCM crypto: the relay
// validates only the shape, never the contents.
function isEnvelope(x) {
  return (
    !!x &&
    typeof x === "object" &&
    typeof x.nonce === "string" &&
    typeof x.ct === "string" &&
    x.nonce.length > 0 &&
    x.ct.length > 0
  );
}

module.exports = { tokenOk, sendJson, readJsonBody, requireAuth, isEnvelope };
