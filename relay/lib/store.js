// Command store for the Bifröst relay.
//
// Production: Neon Postgres over its HTTP SQL endpoint (the same protocol
// the @neondatabase/serverless driver uses), so the relay needs zero npm
// dependencies. DATABASE_URL selects this path.
//
// Development: when DATABASE_URL is unset, an in-memory store with the same
// interface is used instead. It exists only so the protocol can be smoke
// tested locally; it is never correct for a real deployment (serverless
// invocations do not share memory).

const crypto = require("node:crypto");

function neonSqlUrl(databaseUrl) {
  const u = new URL(databaseUrl);
  return `https://${u.hostname}/sql`;
}

async function neonQuery(databaseUrl, query, params) {
  const res = await fetch(neonSqlUrl(databaseUrl), {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "Neon-Connection-String": databaseUrl,
    },
    body: JSON.stringify({ query, params }),
  });
  if (!res.ok) {
    const text = await res.text();
    throw new Error(`neon sql failed (${res.status}): ${text.slice(0, 300)}`);
  }
  const data = await res.json();
  return data.rows || [];
}

class NeonStore {
  constructor(databaseUrl) {
    this.databaseUrl = databaseUrl;
    this.ready = null;
  }

  async ensureSchema() {
    if (!this.ready) {
      this.ready = neonQuery(
        this.databaseUrl,
        `CREATE TABLE IF NOT EXISTS relay_commands (
           id uuid PRIMARY KEY,
           created_at timestamptz NOT NULL DEFAULT now(),
           claimed_at timestamptz,
           done_at timestamptz,
           status text NOT NULL DEFAULT 'pending',
           kind text NOT NULL,
           payload jsonb NOT NULL,
           result jsonb
         )`,
        []
      );
    }
    return this.ready;
  }

  async insert(kind, payload) {
    await this.ensureSchema();
    const id = crypto.randomUUID();
    // Lazy TTL cleanup: finished commands older than an hour are dropped.
    await neonQuery(
      this.databaseUrl,
      `DELETE FROM relay_commands WHERE status = 'done' AND done_at < now() - interval '1 hour'`,
      []
    );
    await neonQuery(
      this.databaseUrl,
      `INSERT INTO relay_commands (id, kind, payload) VALUES ($1, $2, $3::jsonb)`,
      [id, kind, JSON.stringify(payload)]
    );
    return id;
  }

  async get(id) {
    await this.ensureSchema();
    const rows = await neonQuery(
      this.databaseUrl,
      `SELECT id, status, kind, payload, result FROM relay_commands WHERE id = $1`,
      [id]
    );
    return rows[0] || null;
  }

  async claimOldest() {
    await this.ensureSchema();
    const rows = await neonQuery(
      this.databaseUrl,
      `UPDATE relay_commands
         SET status = 'claimed', claimed_at = now()
       WHERE id = (
         SELECT id FROM relay_commands
          WHERE status = 'pending'
          ORDER BY created_at ASC
          LIMIT 1
          FOR UPDATE SKIP LOCKED
       )
       RETURNING id, kind, payload`,
      []
    );
    return rows[0] || null;
  }

  async complete(id, result) {
    await this.ensureSchema();
    const rows = await neonQuery(
      this.databaseUrl,
      `UPDATE relay_commands
         SET status = 'done', done_at = now(), result = $2::jsonb
       WHERE id = $1 AND status = 'claimed'
       RETURNING id`,
      [id, JSON.stringify(result)]
    );
    return rows.length > 0;
  }

  // --- Agent instruction inbox -------------------------------------------
  // Instructions are always E2E envelopes: payload_enc and reply_enc hold
  // AES-256-GCM ciphertext only. The `agent` column exists from day one
  // (Phase 1 has a single agent, 'primary'); it is set on claim and on
  // reply so every instruction stays attributable.

  async ensureInstructionsSchema() {
    if (!this.readyI) {
      this.readyI = neonQuery(
        this.databaseUrl,
        `CREATE TABLE IF NOT EXISTS instructions (
           id uuid PRIMARY KEY,
           created_at timestamptz NOT NULL DEFAULT now(),
           agent text NOT NULL DEFAULT 'primary',
           payload_enc jsonb NOT NULL,
           status text NOT NULL DEFAULT 'pending',
           claimed_at timestamptz,
           reply_enc jsonb,
           replied_at timestamptz
         )`,
        []
      );
    }
    return this.readyI;
  }

  async insertInstruction(payloadEnc) {
    await this.ensureInstructionsSchema();
    const id = crypto.randomUUID();
    // Lazy TTL cleanup: finished instructions older than 7 days are dropped.
    await neonQuery(
      this.databaseUrl,
      `DELETE FROM instructions
        WHERE status IN ('done', 'failed')
          AND replied_at < now() - interval '7 days'`,
      []
    );
    await neonQuery(
      this.databaseUrl,
      `INSERT INTO instructions (id, payload_enc) VALUES ($1, $2::jsonb)`,
      [id, JSON.stringify(payloadEnc)]
    );
    return id;
  }

  async listInstructions(limit) {
    await this.ensureInstructionsSchema();
    return neonQuery(
      this.databaseUrl,
      `SELECT id, created_at, agent, payload_enc, status, claimed_at, reply_enc, replied_at
         FROM instructions
        ORDER BY created_at DESC
        LIMIT $1`,
      [limit]
    );
  }

  async listPendingInstructions() {
    await this.ensureInstructionsSchema();
    return neonQuery(
      this.databaseUrl,
      `SELECT id, created_at, agent, payload_enc, status
         FROM instructions
        WHERE status = 'pending'
        ORDER BY created_at ASC`,
      []
    );
  }

  async claimInstruction(id, agent) {
    await this.ensureInstructionsSchema();
    const rows = await neonQuery(
      this.databaseUrl,
      `UPDATE instructions
          SET status = 'claimed', claimed_at = now(), agent = $2
        WHERE id = $1 AND status = 'pending'
        RETURNING id`,
      [id, agent]
    );
    return rows.length > 0;
  }

  async replyInstruction(id, agent, replyEnc, outcome) {
    await this.ensureInstructionsSchema();
    const rows = await neonQuery(
      this.databaseUrl,
      `UPDATE instructions
          SET status = $2, reply_enc = $3::jsonb, replied_at = now(), agent = $4
        WHERE id = $1 AND status = 'claimed'
        RETURNING id`,
      [id, outcome, JSON.stringify(replyEnc), agent]
    );
    return rows.length > 0;
  }

  async getInstruction(id) {
    await this.ensureInstructionsSchema();
    const rows = await neonQuery(
      this.databaseUrl,
      `SELECT id, status FROM instructions WHERE id = $1`,
      [id]
    );
    return rows[0] || null;
  }
}

class MemoryStore {
  constructor() {
    this.rows = new Map();
  }

  async insert(kind, payload) {
    const id = crypto.randomUUID();
    this.rows.set(id, {
      id,
      status: "pending",
      kind,
      payload,
      result: null,
      created_at: new Date().toISOString(),
    });
    return id;
  }

  async get(id) {
    return this.rows.get(id) || null;
  }

  async claimOldest() {
    const pending = [...this.rows.values()]
      .filter((r) => r.status === "pending")
      .sort((a, b) => a.created_at.localeCompare(b.created_at));
    if (!pending.length) return null;
    pending[0].status = "claimed";
    return pending[0];
  }

  async complete(id, result) {
    const row = this.rows.get(id);
    if (!row || row.status !== "claimed") return false;
    row.status = "done";
    row.result = result;
    return true;
  }

  // --- Agent instruction inbox (memory mirror of the Neon store) --------

  async insertInstruction(payloadEnc) {
    const id = crypto.randomUUID();
    this.instructions = this.instructions || new Map();
    this.instructions.set(id, {
      id,
      created_at: new Date().toISOString(),
      agent: "primary",
      payload_enc: payloadEnc,
      status: "pending",
      claimed_at: null,
      reply_enc: null,
      replied_at: null,
    });
    return id;
  }

  async listInstructions(limit) {
    this.instructions = this.instructions || new Map();
    return [...this.instructions.values()]
      .sort((a, b) => b.created_at.localeCompare(a.created_at))
      .slice(0, limit);
  }

  async listPendingInstructions() {
    this.instructions = this.instructions || new Map();
    return [...this.instructions.values()]
      .filter((r) => r.status === "pending")
      .sort((a, b) => a.created_at.localeCompare(b.created_at));
  }

  async claimInstruction(id, agent) {
    this.instructions = this.instructions || new Map();
    const row = this.instructions.get(id);
    if (!row || row.status !== "pending") return false;
    row.status = "claimed";
    row.claimed_at = new Date().toISOString();
    row.agent = agent;
    return true;
  }

  async replyInstruction(id, agent, replyEnc, outcome) {
    this.instructions = this.instructions || new Map();
    const row = this.instructions.get(id);
    if (!row || row.status !== "claimed") return false;
    row.status = outcome;
    row.reply_enc = replyEnc;
    row.replied_at = new Date().toISOString();
    row.agent = agent;
    return true;
  }

  async getInstruction(id) {
    this.instructions = this.instructions || new Map();
    return this.instructions.get(id) || null;
  }
}

let singleton = null;

function getStore() {
  if (!singleton) {
    singleton = process.env.DATABASE_URL
      ? new NeonStore(process.env.DATABASE_URL)
      : new MemoryStore();
  }
  return singleton;
}

module.exports = { getStore };
