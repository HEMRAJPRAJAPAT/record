const path = require('path');

process.env.FIREBASE_SERVICE_ACCOUNT_PATH = path.join(
  __dirname,
  'fixtures',
  'fake-service-account.json'
);

const mockFirebaseSend = jest.fn();

// Mocks the REAL, current firebase-admin module shape (modular imports from
// firebase-admin/app and firebase-admin/messaging), not the old namespaced
// admin.credential.cert()/admin.messaging() surface that firebase-admin
// removed in v12+. Mocking the wrong (old) shape is exactly what let a real
// breakage ship undetected before — see the comment in fcmService.js.
jest.mock('firebase-admin/app', () => ({
  initializeApp: jest.fn(() => ({})),
  cert: jest.fn(() => ({})),
  getApps: jest.fn(() => []),
}));

jest.mock('firebase-admin/messaging', () => ({
  getMessaging: jest.fn(() => ({
    send: mockFirebaseSend,
  })),
}));

const request = require('supertest');
const app = require('../src/app');
const { query, pool } = require('../src/db/pool');

afterAll(async () => {
  await pool.end();
});

afterEach(() => {
  mockFirebaseSend.mockReset();
});

async function registerDevice(role) {
  const res = await request(app).post('/api/devices/register').send({ role });
  return res.body;
}

async function setupActivePairingWithRecorderFcmToken() {
  const recorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');

  await request(app)
    .post('/api/devices/fcm-token')
    .set('Authorization', `Bearer ${recorder.deviceToken}`)
    .send({ fcmToken: 'test-fcm-token-abc' });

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

async function setupActivePairingWithoutRecorderFcmToken() {
  const recorder = await registerDevice('recorder');
  const controller = await registerDevice('controller');

  // Deliberately skip POST /api/devices/fcm-token so the recorder has no
  // fcm_token on file.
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

function waitForSettled() {
  return new Promise((resolve) => setImmediate(resolve));
}

test('successful FCM send transitions command to DELIVERED', async () => {
  mockFirebaseSend.mockResolvedValueOnce('message-id-123');
  const { controllerToken } = await setupActivePairingWithRecorderFcmToken();
  const res = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  await waitForSettled();

  const row = await query('SELECT state FROM commands WHERE id = $1', [res.body.commandId]);
  expect(row.rows[0].state).toBe('DELIVERED');
});

test('command pushes are sent at high priority so the recorder can start its foreground service from the background', async () => {
  mockFirebaseSend.mockResolvedValueOnce('message-id-high-prio');
  const { controllerToken } = await setupActivePairingWithRecorderFcmToken();
  await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  await waitForSettled();

  expect(mockFirebaseSend).toHaveBeenCalledTimes(1);
  const message = mockFirebaseSend.mock.calls[0][0];
  // High priority is what grants the Android background foreground-service-start
  // exemption that remote-triggered recording depends on.
  expect(message.android.priority).toBe('high');
});

test('failed FCM send transitions command to FAILED with a reason', async () => {
  mockFirebaseSend.mockRejectedValueOnce(new Error('registration-token-not-registered'));
  const { controllerToken } = await setupActivePairingWithRecorderFcmToken();
  const res = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  await waitForSettled();

  const row = await query('SELECT state, failure_reason FROM commands WHERE id = $1', [res.body.commandId]);
  expect(row.rows[0].state).toBe('FAILED');
  expect(row.rows[0].failure_reason).toContain('registration-token-not-registered');
});

test('a recorder with no registered fcm_token transitions the command to FAILED with a reason', async () => {
  const { controllerToken } = await setupActivePairingWithoutRecorderFcmToken();
  const res = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  await waitForSettled();

  // No fcm_token on file means fcmService.sendCommand (and thus
  // admin.messaging().send) is never even attempted for this command.
  expect(mockFirebaseSend).not.toHaveBeenCalled();

  const row = await query('SELECT state, failure_reason FROM commands WHERE id = $1', [res.body.commandId]);
  expect(row.rows[0].state).toBe('FAILED');
  expect(row.rows[0].failure_reason).toContain('no fcm_token registered for recorder');
});
