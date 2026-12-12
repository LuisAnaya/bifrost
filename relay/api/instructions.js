// POST /api/instructions  (app -> relay: post an instruction)
// Body: { enc: { v, nonce, ct } } — instructions are ALWAYS E2E envelopes;
// the relay stores ciphertext only and refuses plaintext bodies.
// Returns: 201 { ok: true, id }
//
// GET /api/instructions  (app -> relay: its own instructions with status
// and reply envelopes, newest first)
// Returns: 200 { ok: true, instructions: [...] }

const { getStore } = require("../lib/store");
const { sendJson, readJsonBody, requireAuth, isEnvelope } = require("../lib/common");

module.exports = async function handler(req, res) {
  if (!requireAuth(req, res)) return;
  const store = getStore();
  if (req.method === "POST") {
    let body;
    try {
      body = await readJsonBody(req, 256 * 1024);
    } catch (e) {
      return sendJson(res, 400, { ok: false, error: String(e.message || e) });
    }
    if (!isEnvelope(body.enc)) {
      return sendJson(res, 400, {
        ok: false,
        error: "instructions must be E2E envelopes ({enc})",
      });
    }
    try {
      const id = await store.insertInstruction(body.enc);
      return sendJson(res, 201, { ok: true, id });
    } catch (e) {
      return sendJson(res, 500, { ok: false, error: String(e.message || e) });
    }
  }
  if (req.method === "GET") {
    const url = new URL(req.url, "http://relay.local");
    const limit = Math.min(
      Math.max(Number(url.searchParams.get("limit")) || 50, 1),
      100
    );
    try {
      const rows = await store.listInstructions(limit);
      return sendJson(res, 200, { ok: true, instructions: rows });
    } catch (e) {
      return sendJson(res, 500, { ok: false, error: String(e.message || e) });
    }
  }
  return sendJson(res, 405, { ok: false, error: "method not allowed" });
};
