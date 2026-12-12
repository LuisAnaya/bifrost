// POST /api/result?id=<uuid>  (phone -> relay: deliver a command result)
// Body: the bridge result JSON verbatim ({ ok, stdout?, stdout_b64?, ... }).

const { getStore } = require("../lib/store");
const { sendJson, readJsonBody, requireAuth } = require("../lib/common");

module.exports = async function handler(req, res) {
  if (req.method !== "POST") {
    return sendJson(res, 405, { ok: false, error: "method not allowed" });
  }
  if (!requireAuth(req, res)) return;
  const url = new URL(req.url, "http://relay.local");
  const id = url.searchParams.get("id") || "";
  if (!id) return sendJson(res, 400, { ok: false, error: "missing id" });
  let result;
  try {
    result = await readJsonBody(req);
  } catch (e) {
    return sendJson(res, 400, { ok: false, error: String(e.message || e) });
  }
  try {
    const done = await getStore().complete(id, result);
    if (!done) return sendJson(res, 409, { ok: false, error: "not claimed" });
    return sendJson(res, 200, { ok: true });
  } catch (e) {
    return sendJson(res, 500, { ok: false, error: String(e.message || e) });
  }
};
