// POST /api/instructions/claim  (agent side: claim one instruction)
// Body: { id, agent }. First claimer wins: claiming an instruction that is
// no longer pending returns 409. The claiming agent is recorded on the row.

const { getStore } = require("../../lib/store");
const { sendJson, readJsonBody, requireAuth } = require("../../lib/common");

module.exports = async function handler(req, res) {
  if (req.method !== "POST") {
    return sendJson(res, 405, { ok: false, error: "method not allowed" });
  }
  if (!requireAuth(req, res)) return;
  let body;
  try {
    body = await readJsonBody(req, 64 * 1024);
  } catch (e) {
    return sendJson(res, 400, { ok: false, error: String(e.message || e) });
  }
  const id = String(body.id || "");
  const agent = String(body.agent || "primary").slice(0, 64) || "primary";
  if (!id) return sendJson(res, 400, { ok: false, error: "missing id" });
  try {
    const store = getStore();
    const claimed = await store.claimInstruction(id, agent);
    if (!claimed) {
      const row = await store.getInstruction(id);
      if (!row) return sendJson(res, 404, { ok: false, error: "not found" });
      return sendJson(res, 409, { ok: false, error: "not pending" });
    }
    return sendJson(res, 200, { ok: true });
  } catch (e) {
    return sendJson(res, 500, { ok: false, error: String(e.message || e) });
  }
};
