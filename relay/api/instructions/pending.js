// GET /api/instructions/pending  (agent side: pending instructions)
// Returns: 200 { ok: true, count, instructions: [{ id, created_at, agent,
// payload_enc }] }. The wake hook polls this and reads only the count; the
// agent reads the envelopes, claims one, executes it and replies.

const { getStore } = require("../../lib/store");
const { sendJson, requireAuth } = require("../../lib/common");

module.exports = async function handler(req, res) {
  if (req.method !== "GET") {
    return sendJson(res, 405, { ok: false, error: "method not allowed" });
  }
  if (!requireAuth(req, res)) return;
  try {
    const rows = await getStore().listPendingInstructions();
    const instructions = rows.map((r) => ({
      id: r.id,
      created_at: r.created_at,
      agent: r.agent,
      payload_enc: r.payload_enc,
    }));
    return sendJson(res, 200, {
      ok: true,
      count: instructions.length,
      instructions,
    });
  } catch (e) {
    return sendJson(res, 500, { ok: false, error: String(e.message || e) });
  }
};
