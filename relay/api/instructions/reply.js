// POST /api/instructions/reply  (agent side: deliver the reply)
// Body: { id, agent, enc: { v, nonce, ct }, outcome: "done" | "failed" }.
// The reply is an E2E envelope like the instruction itself; the relay
// stores ciphertext only. The instruction must be claimed first (409 if
// not). The replying agent is recorded on the row.

const { getStore } = require("../../lib/store");
const { sendJson, readJsonBody, requireAuth, isEnvelope } = require("../../lib/common");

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
  const id = String(body.id || "");
  const agent = String(body.agent || "primary").slice(0, 64) || "primary";
  const outcome = body.outcome === "failed" ? "failed" : body.outcome === "done" ? "done" : null;
  if (!id) return sendJson(res, 400, { ok: false, error: "missing id" });
  if (!outcome) {
    return sendJson(res, 400, { ok: false, error: "outcome must be done|failed" });
  }
  if (!isEnvelope(body.enc)) {
    return sendJson(res, 400, {
      ok: false,
      error: "replies must be E2E envelopes ({enc})",
    });
  }
  try {
    const store = getStore();
    const done = await store.replyInstruction(id, agent, body.enc, outcome);
    if (!done) {
      const row = await store.getInstruction(id);
      if (!row) return sendJson(res, 404, { ok: false, error: "not found" });
      return sendJson(res, 409, { ok: false, error: "not claimed" });
    }
    return sendJson(res, 200, { ok: true });
  } catch (e) {
    return sendJson(res, 500, { ok: false, error: String(e.message || e) });
  }
};
