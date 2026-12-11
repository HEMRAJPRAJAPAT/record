const fs = require('fs');
const path = require('path');
const request = require('supertest');
const app = require('../src/app');
const { query, pool } = require('../src/db/pool');
const commandService = require('../src/services/commandService');
const recordingsRouter = require('../src/routes/recordings');
const storageService = require('../src/services/storageService');

// This suite never exercises FCM delivery; inject a no-op sender exactly as
// commands.test.js does, so no pairing needs a registered fcm_token.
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

async function setupActivePairingWithStartCommand() {
  const pairing = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${pairing.controllerToken}`)
    .send({ type: 'START_RECORDING' })
    .expect(201);
  return { ...pairing, startCommandId: created.body.commandId };
}

async function createCommandInAnotherPairing() {
  const { controllerToken } = await setupActivePairing();
  const created = await request(app)
    .post('/api/commands')
    .set('Authorization', `Bearer ${controllerToken}`)
    .send({ type: 'START_RECORDING' })
    .expect(201);
  return created.body.commandId;
}

async function setupCompletedRecording() {
  const { recorderToken, controllerToken, startCommandId } = await setupActivePairingWithStartCommand();
  const res = await request(app)
    .post('/api/recordings')
    .set('Authorization', `Bearer ${recorderToken}`)
    .field('startCommandId', startCommandId)
    .field('durationSeconds', '12')
    .field('stopReason', 'command')
    .attach('file', Buffer.from('fake-audio'), 'clip.m4a')
    .expect(201);
  return { recordingId: res.body.recordingId, controllerToken, recorderToken };
}

test('recorder uploads a recording linked to its own active pairing', async () => {
  const { recorderToken, startCommandId } = await setupActivePairingWithStartCommand();
  const res = await request(app)
    .post('/api/recordings')
    .set('Authorization', `Bearer ${recorderToken}`)
    .field('startCommandId', startCommandId)
    .field('durationSeconds', '12')
    .field('stopReason', 'command')
    .attach('file', Buffer.from('fake-audio'), 'clip.m4a');
  expect(res.status).toBe(201);
  expect(res.body.status).toBe('completed');
  expect(res.body.recordingId).toBeTruthy();
});

test('uploading with a startCommandId from a different pairing is rejected', async () => {
  const { recorderToken } = await setupActivePairing();
  const otherPairingCommandId = await createCommandInAnotherPairing();
  const res = await request(app)
    .post('/api/recordings')
    .set('Authorization', `Bearer ${recorderToken}`)
    .field('startCommandId', otherPairingCommandId)
    .field('durationSeconds', '12')
    .field('stopReason', 'command')
    .attach('file', Buffer.from('fake-audio'), 'clip.m4a');
  expect(res.status).toBe(403);

  const rows = await query('SELECT * FROM recordings WHERE start_command_id = $1', [otherPairingCommandId]);
  expect(rows.rows.length).toBe(0);
});

test('a controller not party to the pairing cannot download the file', async () => {
  const { recordingId } = await setupCompletedRecording();
  const otherController = await registerDevice('controller');
  const res = await request(app)
    .get(`/api/recordings/${recordingId}/file`)
    .set('Authorization', `Bearer ${otherController.deviceToken}`);
  expect(res.status).toBe(403);
});

test('controller lists only its own pairing recordings', async () => {
  const { controllerToken } = await setupCompletedRecording();
  const res = await request(app).get('/api/recordings').set('Authorization', `Bearer ${controllerToken}`);
  expect(res.status).toBe(200);
  expect(res.body.length).toBeGreaterThan(0);
  expect(res.body[0]).toMatchObject({
    status: 'completed',
    durationSeconds: 12,
    stopReason: 'command',
  });
  expect(res.body[0]).toHaveProperty('id');
  expect(res.body[0]).toHaveProperty('createdAt');
});

test('a controller downloads its own pairing recording file and gets the uploaded bytes back', async () => {
  const { recordingId, controllerToken } = await setupCompletedRecording();
  const res = await request(app)
    .get(`/api/recordings/${recordingId}/file`)
    .set('Authorization', `Bearer ${controllerToken}`);
  expect(res.status).toBe(200);
  expect(res.body).toEqual(Buffer.from('fake-audio'));
});

test('uploaded file is actually written to disk under data/recordings and is readable back', async () => {
  const { recordingId } = await setupCompletedRecording();
  const row = await query('SELECT file_path FROM recordings WHERE id = $1', [recordingId]);
  const filePath = row.rows[0].file_path;
  const absolute = path.join(__dirname, '../data/recordings', filePath);
  expect(fs.existsSync(absolute)).toBe(true);
  expect(fs.readFileSync(absolute)).toEqual(Buffer.from('fake-audio'));
});

test('GET /api/recordings with no active pairing returns 200 and an empty array', async () => {
  const { deviceToken } = await registerDevice('controller');
  const res = await request(app).get('/api/recordings').set('Authorization', `Bearer ${deviceToken}`);
  expect(res.status).toBe(200);
  expect(res.body).toEqual([]);
});

test('an upload exceeding the configured size limit is rejected with 413, not a crash', async () => {
  const { recorderToken, startCommandId } = await setupActivePairingWithStartCommand();
  const oversized = Buffer.alloc(recordingsRouter.MAX_UPLOAD_BYTES + 1);
  const res = await request(app)
    .post('/api/recordings')
    .set('Authorization', `Bearer ${recorderToken}`)
    .field('startCommandId', startCommandId)
    .field('durationSeconds', '12')
    .field('stopReason', 'command')
    .attach('file', oversized, 'clip.m4a');
  expect(res.status).toBe(413);

  // Confirm the server is still alive/responsive after handling the
  // oversized upload (i.e. this genuinely didn't crash the process).
  const after = await request(app)
    .get('/api/recordings')
    .set('Authorization', `Bearer ${recorderToken}`);
  expect(after.status).toBe(403); // wrong role for this endpoint, but a real response
}, 30000);

test('a fractional durationSeconds is rejected with 400 and never writes a file', async () => {
  const { recorderToken, startCommandId } = await setupActivePairingWithStartCommand();
  const saveSpy = jest.spyOn(storageService, 'save');

  const res = await request(app)
    .post('/api/recordings')
    .set('Authorization', `Bearer ${recorderToken}`)
    .field('startCommandId', startCommandId)
    .field('durationSeconds', '12.5')
    .field('stopReason', 'command')
    .attach('file', Buffer.from('fake-audio'), 'clip.m4a');

  expect(res.status).toBe(400);
  expect(saveSpy).not.toHaveBeenCalled();

  saveSpy.mockRestore();
});

test('durationSeconds over MAX_RECORDING_DURATION_SECONDS is rejected with 400', async () => {
  const { recorderToken, startCommandId } = await setupActivePairingWithStartCommand();
  const res = await request(app)
    .post('/api/recordings')
    .set('Authorization', `Bearer ${recorderToken}`)
    .field('startCommandId', startCommandId)
    .field('durationSeconds', String(storageService.MAX_RECORDING_DURATION_SECONDS + 1))
    .field('stopReason', 'command')
    .attach('file', Buffer.from('fake-audio'), 'clip.m4a');

  expect(res.status).toBe(400);
});

test('a DB insert failure after the file is written removes the orphaned file instead of leaking it', async () => {
  const { recorderToken, startCommandId } = await setupActivePairingWithStartCommand();

  const saveSpy = jest.spyOn(storageService, 'save');
  const originalQuery = pool.query.bind(pool);
  const querySpy = jest.spyOn(pool, 'query').mockImplementation((text, params) => {
    if (typeof text === 'string' && text.includes('INSERT INTO recordings')) {
      return Promise.reject(new Error('simulated db failure'));
    }
    return originalQuery(text, params);
  });

  const res = await request(app)
    .post('/api/recordings')
    .set('Authorization', `Bearer ${recorderToken}`)
    .field('startCommandId', startCommandId)
    .field('durationSeconds', '12')
    .field('stopReason', 'command')
    .attach('file', Buffer.from('fake-audio'), 'clip.m4a');

  querySpy.mockRestore();

  expect(res.status).toBe(500);
  expect(saveSpy.mock.results.length).toBeGreaterThan(0);
  const savedPath = await saveSpy.mock.results[0].value;
  saveSpy.mockRestore();

  const absolute = path.join(__dirname, '../data/recordings', savedPath);
  expect(fs.existsSync(absolute)).toBe(false);

  const rows = await query('SELECT * FROM recordings WHERE start_command_id = $1', [startCommandId]);
  expect(rows.rows.length).toBe(0);
});

test('a recorder with no active pairing cannot upload', async () => {
  const { deviceToken } = await registerDevice('recorder');
  const res = await request(app)
    .post('/api/recordings')
    .set('Authorization', `Bearer ${deviceToken}`)
    .field('startCommandId', '00000000-0000-0000-0000-000000000000')
    .field('durationSeconds', '12')
    .field('stopReason', 'command')
    .attach('file', Buffer.from('fake-audio'), 'clip.m4a');
  expect(res.status).toBe(403);
});
