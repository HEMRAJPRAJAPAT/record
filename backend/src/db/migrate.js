const fs = require('fs');
const path = require('path');
const { pool } = require('./pool');

/**
 * Ensures the database schema exists. Safe to call on every startup: it checks
 * whether the core `devices` table is already present and only applies
 * schema.sql when it is missing (a fresh database, e.g. a newly provisioned
 * hosted Postgres). schema.sql is not itself idempotent (it uses bare CREATE
 * TYPE/TABLE), so this guard — rather than running it unconditionally — is what
 * makes startup repeatable.
 */
async function ensureSchema() {
  const exists = await pool.query("SELECT to_regclass('public.devices') AS t");
  if (!exists.rows[0].t) {
    const schemaPath = path.join(__dirname, 'schema.sql');
    const sql = fs.readFileSync(schemaPath, 'utf8');
    console.log('Applying database schema (first run on this database)...');
    await pool.query(sql);
    console.log('Database schema applied.');
  }

  // Incremental migrations for databases created before a column existed. Each
  // is idempotent (IF NOT EXISTS), so running them on every startup is safe.
  // file_data holds the recording bytes in the database, so recordings survive
  // on hosts with an ephemeral filesystem (e.g. Render) where files written to
  // disk are wiped on restart/redeploy.
  await pool.query('ALTER TABLE recordings ADD COLUMN IF NOT EXISTS file_data BYTEA');
}

module.exports = { ensureSchema };
