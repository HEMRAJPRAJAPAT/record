const http = require('http');
const request = require('supertest');
const WebSocket = require('ws');
const app = require('../src/app');
const { pool, query } = require('../src/db/pool');
const commandService = require('../src/services/commandService');
const { attachWebSocketServer, INTERNAL_ERROR_CLOSE_CODE } = require('../src/ws/wsServer');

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

test('a connection that errors on the server side does not crash the process', async () => {
  // Node's EventEmitter rethrows an 'error' event with zero listeners,
  // which would surface here as an uncaughtException and (outside a test
  // harness) crash the whole process. Guard against a regression of the
  // ws.on('error', ...) handler in wsServer.js by asserting no
  // uncaughtException fires for the duration of this test.
  const uncaughtHandler = jest.fn();
  process.on('uncaughtException', uncaughtHandler);

  try {
    const { deviceToken } = await registerDevice('controller');
    const ws = new WebSocket(`ws://localhost:${port}/ws?token=${deviceToken}`);
    await new Promise(resolve => ws.on('open', resolve));

    // Write a raw, protocol-invalid WebSocket frame directly on the
    // underlying TCP socket (bypassing the `ws` library's own framing):
    // FIN=1, RSV=000, opcode=0xF (reserved/invalid), length=0. This makes
    // the server's Receiver emit a real 'error' event on that connection's
    // WebSocket instance — exactly the condition the fix guards against —
    // rather than merely simulating one.
    await new Promise((resolve, reject) => {
      ws._socket.write(Buffer.from([0x8f, 0x00]), err => (err ? reject(err) : resolve()));
    });

    // Give the server a tick to receive and process the bad frame.
    await new Promise(resolve => setTimeout(resolve, 200));
  } finally {
    process.removeListener('uncaughtException', uncaughtHandler);
  }

  expect(uncaughtHandler).not.toHaveBeenCalled();
});

test('a freshly-connected controller immediately receives the recorder\'s current device.status', async () => {
  const { recorderDeviceId, controllerToken } = await setupActivePairing();
  await query('UPDATE devices SET last_seen_at = now() WHERE id = $1', [recorderDeviceId]);

  const ws = new WebSocket(`ws://localhost:${port}/ws?token=${controllerToken}`);
  const messagePromise = new Promise(resolve => ws.on('message', data => resolve(JSON.parse(data))));
  await new Promise(resolve => ws.on('open', resolve));

  const message = await messagePromise;
  expect(message).toEqual({ type: 'device.status', recorderOnline: true });

  ws.close();
});

test('a DB failure during WS token lookup closes with 1011, not 4401', async () => {
  const { deviceToken } = await registerDevice('controller');

  const spy = jest.spyOn(pool, 'query').mockImplementation(() => Promise.reject(new Error('simulated db failure')));
  try {
    const ws = new WebSocket(`ws://localhost:${port}/ws?token=${deviceToken}`);
    const code = await new Promise(resolve => ws.on('close', resolve));
    expect(code).toBe(INTERNAL_ERROR_CLOSE_CODE);
    expect(code).not.toBe(4401);
  } finally {
    spy.mockRestore();
  }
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
