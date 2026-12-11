const crypto = require('crypto');
const { query } = require('../db/pool');

const PAIRING_CODE_TTL_MS = 600_000; // 10 minutes

class NotFoundError extends Error {}
class ExpiredError extends Error {}
class ConflictError extends Error {}

function generateCode() {
  const n = crypto.randomInt(0, 1_000_000);
  return String(n).padStart(6, '0');
}

async function startPairing(recorderDeviceId) {
  const pairingCode = generateCode();
  const expiresAt = new Date(Date.now() + PAIRING_CODE_TTL_MS);

  await query(
    `INSERT INTO pairings (recorder_device_id, pairing_code, pairing_code_expires_at, status)
     VALUES ($1, $2, $3, 'pending')`,
    [recorderDeviceId, pairingCode, expiresAt]
  );

  return { pairingCode, expiresAt };
}

async function claimPairing(controllerDeviceId, pairingCode) {
  const result = await query(
    `SELECT * FROM pairings WHERE pairing_code = $1 AND status = 'pending' ORDER BY created_at DESC LIMIT 1`,
    [pairingCode]
  );

  if (result.rows.length === 0) {
    throw new NotFoundError('unknown pairing code');
  }

  const pairing = result.rows[0];

  if (new Date(pairing.pairing_code_expires_at).getTime() < Date.now()) {
    throw new ExpiredError('pairing code expired');
  }

  try {
    const updateResult = await query(
      `UPDATE pairings SET controller_device_id = $1, status = 'active'
       WHERE id = $2 AND status = 'pending'
       RETURNING *`,
      [controllerDeviceId, pairing.id]
    );

    if (updateResult.rows.length === 0) {
      throw new NotFoundError('unknown pairing code');
    }

    return updateResult.rows[0];
  } catch (err) {
    if (err.code === '23505') {
      throw new ConflictError('device already has an active pairing');
    }
    throw err;
  }
}

async function getActivePairingForDevice(deviceId) {
  const result = await query(
    `SELECT * FROM pairings
     WHERE status = 'active' AND (recorder_device_id = $1 OR controller_device_id = $1)
     LIMIT 1`,
    [deviceId]
  );

  return result.rows[0] || null;
}

module.exports = {
  PAIRING_CODE_TTL_MS,
  generateCode,
  startPairing,
  claimPairing,
  getActivePairingForDevice,
  NotFoundError,
  ExpiredError,
  ConflictError,
};
