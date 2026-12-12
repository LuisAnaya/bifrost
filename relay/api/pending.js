// GET /api/pending  (phone -> relay: claim the oldest pending command)
// Returns: 200 { ok: true, id, kind, ...payload } or 204 when idle.

const { getStore } = require("../lib/store");
const { sendJson, requireAuth } = require("../lib/common");

module.exports = async function handler(req, res) {
  if (req.method !== "GET") {
    return sendJson(res, 405, { ok: false, error: "method not allowed" });
  }
  if (!requireAuth(req, res)) return;
  try {
    const row = await getStore().claimOldest();
    if (!row) {
      res.statusCode = 204;
      return res.end();
    }
    const payload = typeof row.payload === "string" ? JSON.parse(row.payload) : row.payload;
    return sendJson(res, 200, { ok: true, id: row.id, kind: row.kind, ...payload });
  } catch (e) {
    return sendJson(res, 500, { ok: false, error: String(e.message || e) });
  }
};
