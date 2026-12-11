const { query, pool } = require('../src/db/pool');
const { sweepExpiredCommands, startExpirySweep } = require('../src/jobs/expireCommands');

afterAll(async () => {
  await pool.end();
});

async function insertPairing() {
  const devices = await query(
    `INSERT INTO devices (role, token_hash) VALUES ('controller', $1), ('recorder', $2) RETURNING id`,
    [`ctl-${Math.random()}`, `rec-${Math.random()}`]
  );
  const pairing = await query(
    `INSERT INTO pairings (controller_device_id, recorder_device_id, status)
     VALUES ($1, $2, 'active') RETURNING id`,
    [devices.rows[0].id, devices.rows[1].id]
  );
  return pairing.rows[0].id;
}

async function insertCommandWithExpiry(pairingId, { state = 'PENDING', expiresAgo = '1 hour' } = {}) {
  const result = await query(
    `INSERT INTO commands (pairing_id, type, state, expires_at)
     VALUES ($1, 'START_RECORDING', $2, now() - $3::interval)
     RETURNING id`,
    [pairingId, state, expiresAgo]
  );
  return result.rows[0].id;
}

async function stateOf(commandId) {
  const row = await query('SELECT state FROM commands WHERE id = $1', [commandId]);
  return row.rows[0].state;
}

test('a PENDING command past its expiry is flipped to EXPIRED', async () => {
  const pairingId = await insertPairing();
  const commandId = await insertCommandWithExpiry(pairingId);

  const count = await sweepExpiredCommands();

  expect(count).toBeGreaterThanOrEqual(1);
  expect(await stateOf(commandId)).toBe('EXPIRED');
});

test('the sweep counts exactly the commands it flips', async () => {
  const pairingId = await insertPairing();
  await insertCommandWithExpiry(pairingId, { state: 'DELIVERED' });
  await insertCommandWithExpiry(pairingId, { state: 'ACKNOWLEDGED' });

  // Snapshot the candidates immediately before sweeping; other test files may
  // be writing to the shared database, so compare against this snapshot.
  const candidates = await query(
    `SELECT count(*) FROM commands
     WHERE expires_at < now() AND state IN ('PENDING','DELIVERED','ACKNOWLEDGED')`
  );
  const count = await sweepExpiredCommands();

  expect(count).toBe(Number(candidates.rows[0].count));
});

test('a command already in a terminal state is left untouched by the sweep', async () => {
  const pairingId = await insertPairing();
  const commandId = await insertCommandWithExpiry(pairingId, { state: 'EXECUTED' });

  await sweepExpiredCommands();

  expect(await stateOf(commandId)).toBe('EXECUTED');
});

test('a FAILED command past its expiry is left untouched by the sweep', async () => {
  const pairingId = await insertPairing();
  const commandId = await insertCommandWithExpiry(pairingId, { state: 'FAILED' });

  await sweepExpiredCommands();

  expect(await stateOf(commandId)).toBe('FAILED');
});

test('a PENDING command that has not yet expired is left alone', async () => {
  const pairingId = await insertPairing();
  const result = await query(
    `INSERT INTO commands (pairing_id, type, state, expires_at)
     VALUES ($1, 'START_RECORDING', 'PENDING', now() + interval '1 hour')
     RETURNING id`,
    [pairingId]
  );
  const commandId = result.rows[0].id;

  await sweepExpiredCommands();

  expect(await stateOf(commandId)).toBe('PENDING');
});

test('startExpirySweep runs periodically and stop() halts it', async () => {
  const pairingId = await insertPairing();
  const handle = startExpirySweep(50);
  expect(typeof handle.stop).toBe('function');

  const first = await insertCommandWithExpiry(pairingId);
  await new Promise(resolve => setTimeout(resolve, 300));
  expect(await stateOf(first)).toBe('EXPIRED');

  handle.stop();
  const second = await insertCommandWithExpiry(pairingId);
  await new Promise(resolve => setTimeout(resolve, 300));
  expect(await stateOf(second)).toBe('PENDING');
});
