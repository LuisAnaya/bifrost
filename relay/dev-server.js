// Local development server: mounts the same handlers Vercel serves, so the
// relay protocol can be smoke tested without deploying.
// Usage: RELAY_TOKEN_HASH=<sha256 hex> node dev-server.js [port]

const http = require("node:http");
const path = require("node:path");

const routes = {
  "/api/health": require(path.join(__dirname, "api", "health")),
  "/api/commands": require(path.join(__dirname, "api", "commands")),
  "/api/command": require(path.join(__dirname, "api", "command")),
  "/api/pending": require(path.join(__dirname, "api", "pending")),
  "/api/result": require(path.join(__dirname, "api", "result")),
  "/api/instructions": require(path.join(__dirname, "api", "instructions")),
  "/api/instructions/pending": require(path.join(__dirname, "api", "instructions", "pending")),
  "/api/instructions/claim": require(path.join(__dirname, "api", "instructions", "claim")),
  "/api/instructions/reply": require(path.join(__dirname, "api", "instructions", "reply")),
};

const port = Number(process.argv[2] || 8378);

http
  .createServer((req, res) => {
    const url = new URL(req.url, "http://relay.local");
    const handler = routes[url.pathname];
    if (!handler) {
      res.statusCode = 404;
      return res.end("not found");
    }
    Promise.resolve(handler(req, res)).catch((e) => {
      res.statusCode = 500;
      res.end(String((e && e.stack) || e));
    });
  })
  .listen(port, () => {
    console.log(`bifrost-relay dev server on http://127.0.0.1:${port}`);
  });
