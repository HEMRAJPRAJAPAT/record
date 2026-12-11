const request = require('supertest');
const app = require('../src/app');
const { pool } = require('../src/db/pool');

afterAll(async () => {
  await pool.end();
});

async function registerDevice(role) {
  const res = await request(app).post('/api/devices/register').send({ role });
  return res.body;
}

test('a malformed UUID route param returns 400 JSON, not a 500 with a stack trace', async () => {
  const { deviceToken } = await registerDevice('controller');
  const res = await request(app)
    .get('/api/commands/not-a-uuid')
    .set('Authorization', `Bearer ${deviceToken}`);

  expect(res.status).toBe(400);
  expect(res.type).toBe('application/json');
  expect(res.body.error).toBeTruthy();
  expect(JSON.stringify(res.body)).not.toMatch(/at Object|at Module|\.js:\d+:\d+/);
});

test('a malformed UUID route param on GET /api/recordings/:id/file returns 400, not 500', async () => {
  const { deviceToken } = await registerDevice('controller');
  const res = await request(app)
    .get('/api/recordings/not-a-uuid/file')
    .set('Authorization', `Bearer ${deviceToken}`);

  expect(res.status).toBe(400);
  expect(res.type).toBe('application/json');
});

test('a malformed JSON request body returns 400 JSON, not a 500 with a stack trace', async () => {
  const res = await request(app)
    .post('/api/devices/register')
    .set('Content-Type', 'application/json')
    .send('{not valid json');

  expect(res.status).toBe(400);
  expect(res.type).toBe('application/json');
  expect(res.body.error).toBeTruthy();
  expect(JSON.stringify(res.body)).not.toMatch(/at Object|at Module|\.js:\d+:\d+/);
});
