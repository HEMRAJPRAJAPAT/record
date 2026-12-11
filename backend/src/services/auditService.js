const { query } = require('../db/pool');

// Shared audit_log writer. `deviceId` is optional — rows not tied to a
// single device (e.g. a command transition spanning two devices) pass null.
async function logAudit(event, metadata, deviceId = null) {
  await query('INSERT INTO audit_log (event, device_id, metadata) VALUES ($1, $2, $3)', [
    event,
    deviceId,
    JSON.stringify(metadata),
  ]);
}

module.exports = { logAudit };
