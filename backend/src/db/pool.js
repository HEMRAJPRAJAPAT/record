const { Pool } = require('pg');

// Hosted Postgres (e.g. Render) requires TLS, but a local dev database on
// localhost does not and will reject an SSL handshake. Enable SSL automatically
// for any non-local database. `rejectUnauthorized: false` accepts the provider's
// managed certificate chain (standard for Render/Heroku-style managed Postgres),
// which otherwise fails Node's default verification.
const connectionString = process.env.DATABASE_URL || '';
const isLocal = /@(localhost|127\.0\.0\.1)[:/]/.test(connectionString);

const pool = new Pool({
  connectionString,
  ssl: isLocal ? false : { rejectUnauthorized: false },
});

// An idle client in the pool (one not currently checked out for a query)
// can still emit an 'error' event on its own - e.g. the Postgres server
// restarting or a network blip severing the connection underneath it. A
// Node EventEmitter with zero 'error' listeners rethrows the error as an
// uncaughtException, which would crash this entire process over what
// should be a recoverable, transient condition. Registering a listener
// here is the fix; it just needs to exist; the pool handles reconnecting
// idle clients on its own.
pool.on('error', err => {
  console.error('Unexpected PG pool error (idle client):', err);
});

function query(text, params) {
  return pool.query(text, params);
}

module.exports = { pool, query };
