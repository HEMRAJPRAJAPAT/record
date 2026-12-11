const crypto = require('crypto');
const { query } = require('../db/pool');
const { logAudit } = require('./auditService');

const PAIRING_CODE_TTL_MS = 600_000; // 10 minutes

class NotFoundError extends Error {}
class ExpiredError extends Error {}
class ConflictError extends Error {}
class ForbiddenError extends Error {}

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
  // Prefer a still-valid pending row for this code. Expired, unswept rows
  // must never shadow a genuinely live one that happens to share the code.
  const liveResult = await query(
    `SELECT * FROM pairings
     WHERE pairing_code = $1 AND status = 'pending' AND pairing_code_expires_at > now()
     ORDER BY created_at DESC LIMIT 1`,
    [pairingCode]
  );

  let pairing;

  if (liveResult.rows.length > 0) {
    pairing = liveResult.rows[0];
  } else {
    const expiredResult = await query(
      `SELECT * FROM pairings WHERE pairing_code = $1 AND status = 'pending' ORDER BY created_at DESC LIMIT 1`,
      [pairingCode]
    );

    if (expiredResult.rows.length === 0) {
      throw new NotFoundError('unknown pairing code');
    }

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

    const claimed = updateResult.rows[0];
    await logAudit(
      'pairing.claimed',
      { pairingId: claimed.id, recorderDeviceId: claimed.recorder_device_id, controllerDeviceId },
      controllerDeviceId
    );

    return claimed;
  } catch (err) {
    if (err.code === '23505') {
      throw new ConflictError('device already has an active pairing');
    }
    throw err;
  }
}

// Breaks a pairing so the recorder can be re-paired with a new controller
// (or vice versa) - e.g. after a controller app reinstall produces a new
// device id, leaving the old pairing permanently dangling with no recovery
// path otherwise (every future claim attempt would 409 forever). Either
// device that is actually party to the pairing may call this; any other
// device is rejected with ForbiddenError. Setting status to 'revoked' moves
// the row out of the `WHERE status = 'active'` scope of the unique partial
// indexes on (recorder_device_id) and (controller_device_id), so a fresh
// pairings/start + pairings/claim cycle for the same recorder (or
// controller) naturally works again afterward.
async function unpair(deviceId, pairingId) {
  const result = await query('SELECT * FROM pairings WHERE id = $1', [pairingId]);
  const pairing = result.rows[0];

  if (!pairing) {
    throw new NotFoundError('unknown pairing');
  }

  if (pairing.recorder_device_id !== deviceId && pairing.controller_device_id !== deviceId) {
    throw new ForbiddenError('not party to this pairing');
  }

  const updateResult = await query(
    `UPDATE pairings SET status = 'revoked'
     WHERE id = $1 AND status = 'active'
     RETURNING *`,
    [pairingId]
  );

  if (updateResult.rows.length === 0) {
    // Not currently active (already revoked, or never got past 'pending').
    // Nothing to unpair.
    throw new NotFoundError('pairing is not active');
  }

  const revoked = updateResult.rows[0];
  await logAudit(
    'pairing.unpaired',
    {
      pairingId: revoked.id,
      recorderDeviceId: revoked.recorder_device_id,
      controllerDeviceId: revoked.controller_device_id,
    },
    deviceId
  );

  return revoked;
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
  unpair,
  NotFoundError,
  ExpiredError,
  ConflictError,
  ForbiddenError,
};
