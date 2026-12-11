const { query, pool } = require('../src/db/pool');
const { checkDeviceStatus } = require('../src/jobs/monitorDeviceStatus');

afterAll(async () => {
  await pool.end();
});

async function setupActivePairing() {
  const devices = await query(
    `INSERT INTO devices (role, token_hash) VALUES ('controller', $1), ('recorder', $2) RETURNING id`,
    [`ctl-${Math.random()}`, `rec-${Math.random()}`]
  );
  const controllerDeviceId = devices.rows[0].id;
  const recorderDeviceId = devices.rows[1].id;

  await query(
    `INSERT INTO pairings (controller_device_id, recorder_device_id, status)
     VALUES ($1, $2, 'active')`,
    [controllerDeviceId, recorderDeviceId]
  );

  return { controllerDeviceId, recorderDeviceId };
}

async function touchLastSeenAt(deviceId, when) {
  await query('UPDATE devices SET last_seen_at = $1 WHERE id = $2', [when, deviceId]);
}

test('a recorder with a recent heartbeat is reported online', async () => {
  const { controllerDeviceId, recorderDeviceId } = await setupActivePairing();
  await touchLastSeenAt(recorderDeviceId, new Date()); // just now
  const sent = [];
  await checkDeviceStatus({ broadcastToDevice: (id, msg) => sent.push([id, msg]) });
  expect(sent).toContainEqual([controllerDeviceId, { type: 'device.status', recorderOnline: true }]);
});

test('a recorder with a stale heartbeat is reported offline', async () => {
  const { controllerDeviceId, recorderDeviceId } = await setupActivePairing();
  await touchLastSeenAt(recorderDeviceId, new Date(Date.now() - 120_000)); // 2 minutes ago
  const sent = [];
  await checkDeviceStatus({ broadcastToDevice: (id, msg) => sent.push([id, msg]) });
  expect(sent).toContainEqual([controllerDeviceId, { type: 'device.status', recorderOnline: false }]);
});

test('an unchanged online status is not re-broadcast on every tick', async () => {
  const { recorderDeviceId } = await setupActivePairing();
  await touchLastSeenAt(recorderDeviceId, new Date());
  const sent = [];
  const broadcastToDevice = (id, msg) => sent.push([id, msg]);
  await checkDeviceStatus({ broadcastToDevice });
  await checkDeviceStatus({ broadcastToDevice });
  expect(sent.length).toBe(1);
});

test("one pairing's broadcast failure does not block other pairings, and is retried next tick", async () => {
  const failing = await setupActivePairing();
  const healthy = await setupActivePairing();
  await touchLastSeenAt(failing.recorderDeviceId, new Date());
  await touchLastSeenAt(healthy.recorderDeviceId, new Date());

  const sent = [];
  const throwingBroadcast = (id, msg) => {
    if (id === failing.controllerDeviceId) {
      throw new Error('socket send failed');
    }
    sent.push([id, msg]);
  };

  // First tick: the failing pairing's broadcast throws, but the healthy
  // pairing in the same tick must still be notified.
  await checkDeviceStatus({ broadcastToDevice: throwingBroadcast });
  expect(sent).toContainEqual([healthy.controllerDeviceId, { type: 'device.status', recorderOnline: true }]);
  expect(sent.some(([id]) => id === failing.controllerDeviceId)).toBe(false);

  // Second tick with a non-throwing broadcast: the healthy pairing's status
  // hasn't changed, so it must not be re-sent, but the failing pairing's
  // flip was never recorded as delivered, so it must be retried now.
  const sentAfterRetry = [];
  await checkDeviceStatus({ broadcastToDevice: (id, msg) => sentAfterRetry.push([id, msg]) });
  expect(sentAfterRetry).toContainEqual([failing.controllerDeviceId, { type: 'device.status', recorderOnline: true }]);
  expect(sentAfterRetry.some(([id]) => id === healthy.controllerDeviceId)).toBe(false);
});
