const { query } = require('../db/pool');

// A recorder is considered online if its last heartbeat is within this
// window. The heartbeat endpoint (`/api/devices/heartbeat`, Task 2) updates
// `devices.last_seen_at` on every authenticated call from any device, so a
// gap this large means the recorder has stopped checking in.
const DEVICE_ONLINE_THRESHOLD_MS = 60_000;

// Injectable hook for relaying live status to the pairing's controller over
// WebSocket (see ../ws/wsServer.js, which exposes broadcastToDevice).
// Defaults to a no-op so this module has no hard dependency on a WebSocket
// server being attached (mirrors commandService's setBroadcast pattern).
let broadcastToDevice = () => {};

function setBroadcast(fn) {
  broadcastToDevice = fn;
}

// pairingId -> last-broadcast online state (boolean). Used so a tick only
// broadcasts when a pairing's online/offline status actually flips since the
// last check, rather than on every tick.
const lastKnownOnlineState = new Map();

function isOnline(lastSeenAt) {
  if (!lastSeenAt) return false;
  return Date.now() - new Date(lastSeenAt).getTime() < DEVICE_ONLINE_THRESHOLD_MS;
}

async function checkDeviceStatus(overrides = {}) {
  const broadcast = overrides.broadcastToDevice || broadcastToDevice;

  const result = await query(
    `SELECT p.id AS pairing_id, p.controller_device_id, d.last_seen_at
     FROM pairings p
     JOIN devices d ON d.id = p.recorder_device_id
     WHERE p.status = 'active' AND p.controller_device_id IS NOT NULL`
  );

  for (const row of result.rows) {
    const recorderOnline = isOnline(row.last_seen_at);
    const previous = lastKnownOnlineState.get(row.pairing_id);

    if (previous === recorderOnline) {
      continue;
    }

    try {
      // Await in case `broadcast` is async (the real broadcastToDevice is
      // synchronous, but overrides in tests/future callers may not be) so a
      // rejection is caught here rather than surfacing as an unhandled
      // rejection after this function has already returned.
      await broadcast(row.controller_device_id, { type: 'device.status', recorderOnline });
    } catch (err) {
      // One pairing's broadcast failure (e.g. a closed/erroring WebSocket)
      // must not abort the loop for the rest of this tick, and must not be
      // recorded as delivered: leave lastKnownOnlineState untouched so the
      // next tick retries this pairing instead of silently dropping it.
      console.error(`device status broadcast failed for pairing ${row.pairing_id}:`, err);
      continue;
    }

    lastKnownOnlineState.set(row.pairing_id, recorderOnline);
  }
}

function startDeviceStatusMonitor(intervalMs) {
  const timer = setInterval(() => {
    checkDeviceStatus().catch(err => {
      console.error('device status monitor failed:', err);
    });
  }, intervalMs);

  return {
    stop() {
      clearInterval(timer);
    },
  };
}

module.exports = {
  DEVICE_ONLINE_THRESHOLD_MS,
  checkDeviceStatus,
  startDeviceStatusMonitor,
  setBroadcast,
  isOnline,
};
