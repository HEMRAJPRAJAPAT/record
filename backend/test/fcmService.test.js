const path = require('path');

process.env.FIREBASE_SERVICE_ACCOUNT_PATH = path.join(
  __dirname,
  'fixtures',
  'fake-service-account.json'
);

const mockFirebaseSend = jest.fn();

jest.mock('firebase-admin', () => ({
  apps: [],
  credential: {
    cert: jest.fn(() => ({})),
  },
  initializeApp: jest.fn(),
  messaging: jest.fn(() => ({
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
