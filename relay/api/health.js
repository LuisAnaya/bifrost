// GET /api/health  (unauthenticated liveness; reports the store mode)

module.exports = async function handler(req, res) {
  res.statusCode = 200;
  res.setHeader("Content-Type", "application/json");
  res.end(
    JSON.stringify({
      ok: true,
      service: "bifrost-relay",
      store: process.env.DATABASE_URL ? "neon" : "memory-dev",
    })
  );
};
