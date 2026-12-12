// POST /api/commands  (agent -> relay: enqueue a command)
// Body: { kind: "adb" | "wake" | "ping", target?, args?, binary?, timeout_ms? }
// Returns: { ok: true, id }

const { getStore } = require("../lib/store");
const { sendJson, readJsonBody, requireAuth } = require("../lib/common");

const KINDS = new Set(["adb", "wake", "ping", "panic"]);

module.exports = async function handler(req, res) {
  if (req.method !== "POST") {
    return sendJson(res, 405, { ok: false, error: "method not allowed" });
  }
  if (!requireAuth(req, res)) return;
  let body;
  try {
    body = await readJsonBody(req, 256 * 1024);
  } catch (e) {
    return sendJson(res, 400, { ok: false, error: String(e.message || e) });
  }
  const kind = body.kind || "adb";
  // End-to-end encrypted commands arrive as an opaque envelope; the relay
  // stores and forwards ciphertext without ever seeing the plaintext.
  if (body.enc && typeof body.enc === "object") {
    try {
      const id = await getStore().insert("enc", { enc: body.enc });
      return sendJson(res, 201, { ok: true, id });
    } catch (e) {
      return sendJson(res, 500, { ok: false, error: String(e.message || e) });
    }
  }
  if (!KINDS.has(kind)) {
    return sendJson(res, 400, { ok: false, error: `unknown kind: ${kind}` });
  }
  const payload = {
    target: body.target || "AUTO",
    args: Array.isArray(body.args) ? body.args.map(String) : [],
    binary: !!body.binary,
    timeout_ms: Math.min(Math.max(Number(body.timeout_ms) || 30000, 1000), 120000),
  };
  try {
    const id = await getStore().insert(kind, payload);
    return sendJson(res, 201, { ok: true, id });
  } catch (e) {
    return sendJson(res, 500, { ok: false, error: String(e.message || e) });
  }
};
