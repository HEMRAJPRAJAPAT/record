const { query, pool } = require('../src/db/pool');

afterAll(async () => {
  await pool.end();
});

test('schema applies and pool can query', async () => {
  const result = await query('SELECT 1 as ok');
  expect(result.rows[0].ok).toBe(1);
});

test('devices table exists with expected columns', async () => {
  const result = await query(
    `SELECT column_name FROM information_schema.columns WHERE table_name = 'devices'`
  );
  const columns = result.rows.map(r => r.column_name);
  expect(columns).toEqual(expect.arrayContaining(['id', 'role', 'token_hash', 'fcm_token']));
});
