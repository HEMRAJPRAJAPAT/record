const request = require('supertest');
const app = require('../src/app');
const { query, pool } = require('../src/db/pool');

afterAll(async () => {
  await pool.end();
});

async function registerDevice(role) {
  const res = await request(app).post('/api/devices/register').send({ role });
  return res.body;
}

async function insertExpiredPairingCode() {
  const recorder = await registerDevice('recorder');
  const code = '123456';
  await query(
    `INSERT INTO pairings (recorder_device_id, pairing_code, pairing_code_expires_at, status)
     VALUES ($1, $2, now() - interval '1 hour', 'pending')`,
    [recorder.deviceId, code]
  );
  return code;
}

async function insertPendingPairingWithCode(recorderDeviceId, code, expiresAt) {
  await query(
    `INSERT INTO pairings (recorder_device_id, pairing_code, pairing_code_expires_at, status)
     VALUES ($1, $2, $3, 'pending')`,
    [recorderDeviceId, code, expiresAt]
  );
}

test('recorder starts pairing and gets a 6-digit code', async () => {
  const { deviceToken } = await registerDevice('recorder');
  const res = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${deviceToken}`);
  expect(res.status).toBe(201);
  expect(res.body.pairingCode).toMatch(/^\d{6}$/);
  expect(res.body.expiresAt).toBeTruthy();
});

test('controller claims a valid code and both devices become paired', async () => {
  const recorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');
  const start = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${recorder.deviceToken}`);
  const claim = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: start.body.pairingCode });
  expect(claim.status).toBe(200);
  expect(claim.body.status).toBe('active');
  expect(claim.body.counterpartDeviceId).toBe(recorder.deviceId);
});

test('claiming an expired code returns 410', async () => {
  const controller = await registerDevice('controller');
  const res = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: await insertExpiredPairingCode() });
  expect(res.status).toBe(410);
});

test('claiming an unknown code returns 404', async () => {
  const controller = await registerDevice('controller');
  const res = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: '000000' });
  expect(res.status).toBe(404);
});

test('claiming when the recorder already has an active pairing returns 409', async () => {
  const recorder = await registerDevice('recorder');
  const controllerA = await registerDevice('controller');
  const controllerB = await registerDevice('controller');

  const startA = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${recorder.deviceToken}`);
  await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controllerA.deviceToken}`)
    .send({ pairingCode: startA.body.pairingCode })
    .expect(200);

  const startB = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${recorder.deviceToken}`);
  const res = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controllerB.deviceToken}`)
    .send({ pairingCode: startB.body.pairingCode });
  expect(res.status).toBe(409);
});

test('GET /pairings/me with no pairing returns 404', async () => {
  const { deviceToken } = await registerDevice('recorder');
  const res = await request(app).get('/api/pairings/me').set('Authorization', `Bearer ${deviceToken}`);
  expect(res.status).toBe(404);
});

test('GET /pairings/me returns the active pairing for both sides', async () => {
  const recorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');
  const start = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${recorder.deviceToken}`);
  await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: start.body.pairingCode })
    .expect(200);

  const recorderMe = await request(app).get('/api/pairings/me').set('Authorization', `Bearer ${recorder.deviceToken}`);
  expect(recorderMe.status).toBe(200);
  expect(recorderMe.body.status).toBe('active');
  expect(recorderMe.body.counterpartDeviceId).toBe(controller.deviceId);

  const controllerMe = await request(app).get('/api/pairings/me').set('Authorization', `Bearer ${controller.deviceToken}`);
  expect(controllerMe.status).toBe(200);
  expect(controllerMe.body.counterpartDeviceId).toBe(recorder.deviceId);
});

test('unpair sets the pairing to revoked', async () => {
  const recorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');
  const start = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${recorder.deviceToken}`);
  const claim = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: start.body.pairingCode })
    .expect(200);

  const res = await request(app)
    .post('/api/pairings/unpair')
    .set('Authorization', `Bearer ${recorder.deviceToken}`)
    .send({ pairingId: claim.body.pairingId });

  expect(res.status).toBe(200);
  expect(res.body.status).toBe('revoked');

  const row = await query('SELECT status FROM pairings WHERE id = $1', [claim.body.pairingId]);
  expect(row.rows[0].status).toBe('revoked');
});

test('a new pairing can be claimed for the same recorder after unpairing', async () => {
  const recorder = await registerDevice('recorder');
  const controllerA = await registerDevice('controller');
  const controllerB = await registerDevice('controller');

  const startA = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${recorder.deviceToken}`);
  const claimA = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controllerA.deviceToken}`)
    .send({ pairingCode: startA.body.pairingCode })
    .expect(200);

  await request(app)
    .post('/api/pairings/unpair')
    .set('Authorization', `Bearer ${recorder.deviceToken}`)
    .send({ pairingId: claimA.body.pairingId })
    .expect(200);

  const startB = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${recorder.deviceToken}`);
  const claimB = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controllerB.deviceToken}`)
    .send({ pairingCode: startB.body.pairingCode });

  expect(claimB.status).toBe(200);
  expect(claimB.body.status).toBe('active');
  expect(claimB.body.counterpartDeviceId).toBe(recorder.deviceId);
});

test('a device not party to the pairing cannot unpair it', async () => {
  const recorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');
  const outsider = await registerDevice('controller');

  const start = await request(app).post('/api/pairings/start').set('Authorization', `Bearer ${recorder.deviceToken}`);
  const claim = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: start.body.pairingCode })
    .expect(200);

  const res = await request(app)
    .post('/api/pairings/unpair')
    .set('Authorization', `Bearer ${outsider.deviceToken}`)
    .send({ pairingId: claim.body.pairingId });

  expect(res.status).toBe(403);

  const row = await query('SELECT status FROM pairings WHERE id = $1', [claim.body.pairingId]);
  expect(row.rows[0].status).toBe('active');
});

test('an unswept expired pending row never shadows a live pending row sharing the same code', async () => {
  const staleRecorder = await registerDevice('recorder');
  const liveRecorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');
  const sharedCode = '654321';

  // Created first (older created_at), but still live.
  await insertPendingPairingWithCode(
    liveRecorder.deviceId,
    sharedCode,
    new Date(Date.now() + 60_000)
  );

  // Created second (newer created_at), but already expired and never swept.
  // A naive "most recent row with this code" lookup would pick this one.
  await insertPendingPairingWithCode(
    staleRecorder.deviceId,
    sharedCode,
    new Date(Date.now() - 60_000)
  );

  const res = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: sharedCode });

  expect(res.status).toBe(200);
  expect(res.body.status).toBe('active');
  expect(res.body.counterpartDeviceId).toBe(liveRecorder.deviceId);
});
