const request = require('supertest');
const app = require('../src/app');
const { query, pool } = require('../src/db/pool');
const commandService = require('../src/services/commandService');

// Mirrors commands.test.js: this suite never exercises FCM delivery.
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

test('register with missing role returns 400 with a validation message', async () => {
  const res = await request(app).post('/api/devices/register').send({});
  expect(res.status).toBe(400);
  expect(res.body.error).toBeTruthy();
});

test('register with an invalid role returns 400 with a validation message', async () => {
  const res = await request(app).post('/api/devices/register').send({ role: 'bogus' });
  expect(res.status).toBe(400);
  expect(res.body.error).toBeTruthy();
  expect(res.body.error).not.toMatch(/ZodError|issues|at Object/i);
});

test('creating a command writes a command.created audit_log row', async () => {
  const { controllerToken } = await setupActivePairing();
  const res = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  const rows = await query(
    `SELECT * FROM audit_log WHERE event = 'command.created' AND metadata->>'commandId' = $1`,
    [res.body.commandId]
  );
  expect(rows.rows.length).toBe(1);
});

test('creating a command with a missing type returns 400 with a validation message', async () => {
  const { controllerToken } = await setupActivePairing();
  const res = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({});
  expect(res.status).toBe(400);
  expect(res.body.error).toBeTruthy();
});

test('creating a command with an invalid type returns 400', async () => {
  const { controllerToken } = await setupActivePairing();
  const res = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'NOT_A_REAL_TYPE' });
  expect(res.status).toBe(400);
  expect(res.body.error).toBeTruthy();
});

test('patching a command with an invalid state returns 400', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });
  const res = await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'NOT_A_REAL_STATE' });
  expect(res.status).toBe(400);
  expect(res.body.error).toBeTruthy();
});

test('claiming a pairing with a malformed pairing code returns 400', async () => {
  const { deviceToken } = await registerDevice('controller');
  const res = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${deviceToken}`)
    .send({ pairingCode: 'not-six-digits' });
  expect(res.status).toBe(400);
  expect(res.body.error).toBeTruthy();
});

test('claiming a pairing with a missing pairing code returns 400', async () => {
  const { deviceToken } = await registerDevice('controller');
  const res = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${deviceToken}`)
    .send({});
  expect(res.status).toBe(400);
  expect(res.body.error).toBeTruthy();
});

test('setting an fcm-token with a missing fcmToken returns 400', async () => {
  const { deviceToken } = await registerDevice('recorder');
  const res = await request(app)
    .post('/api/devices/fcm-token')
    .set('Authorization', `Bearer ${deviceToken}`)
    .send({});
  expect(res.status).toBe(400);
  expect(res.body.error).toBeTruthy();
});

test('device registration writes a device.registered audit_log row with the device_id set', async () => {
  const res = await request(app).post('/api/devices/register').send({ role: 'recorder' });
  const rows = await query(`SELECT * FROM audit_log WHERE event = 'device.registered' AND device_id = $1`, [
    res.body.deviceId,
  ]);
  expect(rows.rows.length).toBe(1);
});

test('claiming a pairing writes a pairing.claimed audit_log row', async () => {
  const recorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');
  const start = await request(app)
    .post('/api/pairings/start')
    .set('Authorization', `Bearer ${recorder.deviceToken}`);
  const claim = await request(app)
    .post('/api/pairings/claim')
    .set('Authorization', `Bearer ${controller.deviceToken}`)
    .send({ pairingCode: start.body.pairingCode });
  expect(claim.status).toBe(200);

  const rows = await query(
    `SELECT * FROM audit_log WHERE event = 'pairing.claimed' AND metadata->>'pairingId' = $1`,
    [claim.body.pairingId]
  );
  expect(rows.rows.length).toBe(1);
});
