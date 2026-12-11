const request = require('supertest');
const app = require('../src/app');
const { query, pool } = require('../src/db/pool');
const commandService = require('../src/services/commandService');

// This suite tests command state-transition logic, not FCM delivery — none
// of its pairings register an fcm_token. Inject a no-op sender so the real
// fcmService-backed default (which would otherwise mark every command
// FAILED for "no fcm_token registered") never runs here; Jest gives each
// test file its own module registry, so this does not leak into other test
// files (fcmService.test.js exercises the real default separately).
commandService.setSendCommand(async () => {});

afterAll(async () => {
  await pool.end();
});

async function registerDevice(role) {
  const res = await request(app).post('/api/devices/register').send({ role });
  return res.body;
}

async function setupActivePairing() {
  const recorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');
  const start = await request(app)
    .post('/api/pairings/start')
    .set('Authorization', `Bearer ${recorder.deviceToken}`);
  await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: start.body.pairingCode })
    .expect(200);

  return {
    recorderDeviceId: recorder.deviceId,
    recorderToken: recorder.deviceToken,
    controllerDeviceId: controller.deviceId,
    controllerToken: controller.deviceToken,
  };
}

async function setupActivePairingWithExpiredCommand() {
  const { recorderDeviceId, recorderToken, controllerDeviceId } = await setupActivePairing();
  const pairingResult = await query(
    `SELECT id FROM pairings WHERE recorder_device_id = $1 AND controller_device_id = $2 AND status = 'active'`,
    [recorderDeviceId, controllerDeviceId]
  );
  const pairingId = pairingResult.rows[0].id;
  const commandResult = await query(
    `INSERT INTO commands (pairing_id, type, state, expires_at)
     VALUES ($1, 'START_RECORDING', 'PENDING', now() - interval '1 hour')
     RETURNING id`,
    [pairingId]
  );
  return { recorderToken, commandId: commandResult.rows[0].id };
}

test('controller creates a command on an active pairing', async () => {
  const { controllerToken } = await setupActivePairing();
  const res = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  expect(res.status).toBe(201);
  // The 201 response must reflect the command's actual current state, not
  // the PENDING row captured at INSERT time - sendFn (a no-op in this
  // suite) may already have transitioned it by the time we respond. Assert
  // against the real DB row rather than hardcoding an expected value, since
  // the resulting state is a function of the sender used.
  const row = await query('SELECT state FROM commands WHERE id = $1', [res.body.commandId]);
  expect(res.body.state).toBe(row.rows[0].state);
});

test('controller with no active pairing cannot create a command', async () => {
  const { deviceToken } = await registerDevice('controller');
  const res = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${deviceToken}`)
    .send({ type: 'START_RECORDING' });
  expect(res.status).toBe(403);
});

test('recorder can transition PENDING -> ACKNOWLEDGED -> EXECUTED', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'ACKNOWLEDGED' })
    .expect(200);
  const final = await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'EXECUTED' })
    .expect(200);
  expect(final.body.state).toBe('EXECUTED');
});

test('repeating the same transition is idempotent, not an error', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'ACKNOWLEDGED' })
    .expect(200);
  const repeated = await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'ACKNOWLEDGED' });
  expect(repeated.status).toBe(200);
  const auditCount = await query(
    `SELECT count(*) FROM audit_log WHERE event = 'command.transitioned' AND metadata->>'commandId' = $1`,
    [created.body.commandId]
  );
  expect(Number(auditCount.rows[0].count)).toBe(1);
});

test('a PATCH after expiry returns 410', async () => {
  const { recorderToken, commandId } = await setupActivePairingWithExpiredCommand();
  const res = await request(app)
    .patch(`/api/commands/${commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'ACKNOWLEDGED' });
  expect(res.status).toBe(410);
});

test('a recorder not party to the pairing cannot PATCH the command', async () => {
  const { controllerToken } = await setupActivePairing();
  const otherRecorder = await registerDevice('recorder');
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  const res = await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${otherRecorder.deviceToken}`)
    .send({ state: 'ACKNOWLEDGED' });
  expect(res.status).toBe(403);
});

test('GET /api/commands/:id returns the command for either paired device', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  const asController = await request(app)
    .get(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${controllerToken}`);
  expect(asController.status).toBe(200);
  expect(asController.body.state).toBe('PENDING');

  const asRecorder = await request(app)
    .get(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`);
  expect(asRecorder.status).toBe(200);
});

test('GET /api/commands/:id returns 403 for a device not party to the pairing', async () => {
  const { controllerToken } = await setupActivePairing();
  const outsider = await registerDevice('recorder');
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  const res = await request(app)
    .get(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${outsider.deviceToken}`);
  expect(res.status).toBe(403);
});

test('GET /api/commands/:id returns 404 for an unknown command', async () => {
  const { controllerToken } = await setupActivePairing();
  const res = await request(app)
    .get('/api/commands/00000000-0000-0000-0000-000000000000')
    .set('Authorization', `Bearer ${controllerToken}`);
  expect(res.status).toBe(404);
});

test('a duplicate PATCH to an already-terminal state after TTL elapsed is a no-op, not 410', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  const commandId = created.body.commandId;

  await request(app)
    .patch(`/api/commands/${commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'ACKNOWLEDGED' })
    .expect(200);
  await request(app)
    .patch(`/api/commands/${commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'EXECUTED' })
    .expect(200);

  const auditCountBefore = await query(
    `SELECT count(*) FROM audit_log WHERE event = 'command.transitioned' AND metadata->>'commandId' = $1`,
    [commandId]
  );

  // Simulate the original TTL having elapsed since creation (TTL is
  // measured from creation, not completion), as would happen if a
  // redelivered push or a retried PATCH arrives minutes after a
  // legitimate, already-successful EXECUTED transition.
  await query(`UPDATE commands SET expires_at = now() - interval '1 hour' WHERE id = $1`, [commandId]);

  const late = await request(app)
    .patch(`/api/commands/${commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'EXECUTED' });

  expect(late.status).toBe(200);
  expect(late.body.state).toBe('EXECUTED');

  const auditCountAfter = await query(
    `SELECT count(*) FROM audit_log WHERE event = 'command.transitioned' AND metadata->>'commandId' = $1`,
    [commandId]
  );
  expect(Number(auditCountAfter.rows[0].count)).toBe(Number(auditCountBefore.rows[0].count));

  // Also confirm a late PATCH requesting a *different* terminal state is
  // likewise a no-op that reports the already-settled terminal state,
  // rather than being forced to EXPIRED.
  const lateDifferent = await request(app)
    .patch(`/api/commands/${commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'FAILED', failureReason: 'retry-storm' });
  expect(lateDifferent.status).toBe(200);
  expect(lateDifferent.body.state).toBe('EXECUTED');
});

test('two near-simultaneous transition attempts write exactly one audit row', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  const commandId = created.body.commandId;

  // Fire two PATCH requests for the same PENDING -> ACKNOWLEDGED transition
  // concurrently (both reading pre-update state is the race the atomic
  // compare-and-swap UPDATE is meant to close). A true concurrent-process
  // race is impractical to force deterministically against a shared pool
  // here, but issuing both requests via Promise.all exercises the same
  // interleaving risk at the DB/connection-pool level: whichever request's
  // UPDATE commits first wins the compare-and-swap, and the loser must
  // re-read and fall through to the no-op branch rather than writing its
  // own audit row.
  const [first, second] = await Promise.all([
    request(app)
      .patch(`/api/commands/${commandId}`)
      .set('Authorization', `Bearer ${recorderToken}`)
      .send({ state: 'ACKNOWLEDGED' }),
    request(app)
      .patch(`/api/commands/${commandId}`)
      .set('Authorization', `Bearer ${recorderToken}`)
      .send({ state: 'ACKNOWLEDGED' }),
  ]);

  expect(first.status).toBe(200);
  expect(second.status).toBe(200);
  expect(first.body.state).toBe('ACKNOWLEDGED');
  expect(second.body.state).toBe('ACKNOWLEDGED');

  const auditCount = await query(
    `SELECT count(*) FROM audit_log WHERE event = 'command.transitioned' AND metadata->>'commandId' = $1 AND metadata->>'to' = 'ACKNOWLEDGED'`,
    [commandId]
  );
  expect(Number(auditCount.rows[0].count)).toBe(1);
});

test('a backward PATCH attempt (ACKNOWLEDGED -> DELIVERED) is a no-op', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  const commandId = created.body.commandId;

  await request(app)
    .patch(`/api/commands/${commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'ACKNOWLEDGED' })
    .expect(200);

  const auditCountBefore = await query(
    `SELECT count(*) FROM audit_log WHERE event = 'command.transitioned' AND metadata->>'commandId' = $1`,
    [commandId]
  );

  const backward = await request(app)
    .patch(`/api/commands/${commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'DELIVERED' });

  expect(backward.status).toBe(200);
  expect(backward.body.state).toBe('ACKNOWLEDGED');

  const auditCountAfter = await query(
    `SELECT count(*) FROM audit_log WHERE event = 'command.transitioned' AND metadata->>'commandId' = $1`,
    [commandId]
  );
  expect(Number(auditCountAfter.rows[0].count)).toBe(Number(auditCountBefore.rows[0].count));
  expect(await query('SELECT state FROM commands WHERE id = $1', [commandId])).toMatchObject({
    rows: [{ state: 'ACKNOWLEDGED' }],
  });
});

test('a client PATCH targeting PENDING is rejected with 400', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  const res = await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'PENDING' });
  expect(res.status).toBe(400);
});

test('a client PATCH targeting EXPIRED is rejected with 400', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  const res = await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'EXPIRED' });
  expect(res.status).toBe(400);
});

test('creating a command writes a command.created audit row', async () => {
  const { controllerToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  const auditCount = await query(
    `SELECT count(*) FROM audit_log WHERE event = 'command.created' AND metadata->>'commandId' = $1`,
    [created.body.commandId]
  );
  expect(Number(auditCount.rows[0].count)).toBe(1);
});
