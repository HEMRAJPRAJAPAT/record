const { Pool } = require('pg');

const pool = new Pool({ connectionString: process.env.DATABASE_URL });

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
