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

test('register recorder returns deviceId and deviceToken', async () => {
  const res = await request(app).post('/api/devices/register').send({ role: 'recorder' });
  expect(res.status).toBe(201);
  expect(res.body.deviceId).toMatch(/^[0-9a-f-]{36}$/);
  expect(res.body.deviceToken).toBeTruthy();
});

test('register with invalid role returns 400', async () => {
  const res = await request(app).post('/api/devices/register').send({ role: 'bogus' });
  expect(res.status).toBe(400);
});

test('protected route without Authorization header returns 401', async () => {
  const res = await request(app).post('/api/devices/heartbeat').send({ remoteControlEnabled: true });
  expect(res.status).toBe(401);
});

test('protected route with wrong token returns 401', async () => {
  const res = await request(app)
    .post('/api/devices/heartbeat')
    .set('Authorization', 'Bearer not-a-real-token')
    .send({ remoteControlEnabled: true });
  expect(res.status).toBe(401);
});

test('heartbeat with valid recorder token updates last_seen_at', async () => {
  const { deviceToken, deviceId } = await registerDevice('recorder');
  await request(app)
    .post('/api/devices/heartbeat')
    .set('Authorization', `Bearer ${deviceToken}`)
    .send({ remoteControlEnabled: true })
    .expect(204);
  const row = await query('SELECT last_seen_at FROM devices WHERE id = $1', [deviceId]);
  expect(row.rows[0].last_seen_at).not.toBeNull();
});

test('fcm-token rejects a controller token with 403', async () => {
  const { deviceToken } = await registerDevice('controller');
  const res = await request(app)
    .post('/api/devices/fcm-token')
    .set('Authorization', `Bearer ${deviceToken}`)
    .send({ fcmToken: 'abc' });
  expect(res.status).toBe(403);
});

test('fcm-token accepts a recorder token and returns 204', async () => {
  const { deviceToken } = await registerDevice('recorder');
  const res = await request(app)
    .post('/api/devices/fcm-token')
    .set('Authorization', `Bearer ${deviceToken}`)
    .send({ fcmToken: 'abc' });
  expect(res.status).toBe(204);
});
