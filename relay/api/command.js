// GET /api/command?id=<uuid>  (agent -> relay: poll for the result)
// Returns: { ok: true, status: "pending" | "claimed" | "done", result? }

const { getStore } = require("../lib/store");
const { sendJson, requireAuth } = require("../lib/common");

module.exports = async function handler(req, res) {
  if (req.method !== "GET") {
    return sendJson(res, 405, { ok: false, error: "method not allowed" });
  }
  if (!requireAuth(req, res)) return;
  const url = new URL(req.url, "http://relay.local");
  const id = url.searchParams.get("id") || "";
  if (!id) return sendJson(res, 400, { ok: false, error: "missing id" });
  try {
    const row = await getStore().get(id);
    if (!row) return sendJson(res, 404, { ok: false, error: "not found" });
    const out = { ok: true, status: row.status };
    if (row.status === "done") out.result = row.result;
    return sendJson(res, 200, out);
  } catch (e) {
    return sendJson(res, 500, { ok: false, error: String(e.message || e) });
  }
};
