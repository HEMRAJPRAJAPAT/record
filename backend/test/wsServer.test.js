const http = require('http');
const request = require('supertest');
const WebSocket = require('ws');
const app = require('../src/app');
const { pool } = require('../src/db/pool');
const commandService = require('../src/services/commandService');
const { attachWebSocketServer } = require('../src/ws/wsServer');

// This suite exercises the WebSocket relay, not FCM delivery — none of its
// pairings register an fcm_token. Inject a no-op sender, same as
// commands.test.js, so the real fcmService-backed default never runs here.
commandService.setSendCommand(async () => {});

let server;
let port;

beforeAll(async () => {
  server = http.createServer(app);
  attachWebSocketServer(server);
  await new Promise(resolve => server.listen(0, resolve));
  port = server.address().port;
});

afterAll(async () => {
  await new Promise(resolve => server.close(resolve));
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

test('connecting with a valid controller token succeeds', async () => {
  const { deviceToken } = await registerDevice('controller');
  const ws = new WebSocket(`ws://localhost:${port}/ws?token=${deviceToken}`);
  await new Promise((resolve, reject) => {
    ws.on('open', resolve);
    ws.on('error', reject);
  });
  expect(ws.readyState).toBe(WebSocket.OPEN);
  ws.close();
});

test('connecting with an invalid token closes with code 4401', async () => {
  const ws = new WebSocket(`ws://localhost:${port}/ws?token=not-a-real-token`);
  const code = await new Promise(resolve => ws.on('close', resolve));
  expect(code).toBe(4401);
});

test('connecting with no token closes with code 4401', async () => {
  const ws = new WebSocket(`ws://localhost:${port}/ws`);
  const code = await new Promise(resolve => ws.on('close', resolve));
  expect(code).toBe(4401);
});

test('a command transition broadcasts command.updated to the connected controller', async () => {
  const { controllerToken, recorderToken } = await setupActivePairing();
  const ws = new WebSocket(`ws://localhost:${port}/ws?token=${controllerToken}`);
  await new Promise(resolve => ws.on('open', resolve));

  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' });

  const messagePromise = new Promise(resolve => ws.on('message', data => resolve(JSON.parse(data))));

  await request(app)
    .patch(`/api/commands/${created.body.commandId}`)
    .set('Authorization', `Bearer ${recorderToken}`)
    .send({ state: 'ACKNOWLEDGED' });

  const message = await messagePromise;
  expect(message).toMatchObject({
    type: 'command.updated',
    commandId: created.body.commandId,
    state: 'ACKNOWLEDGED',
  });

  ws.close();
});
