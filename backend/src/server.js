const http = require('http');
const app = require('./app');
const { attachWebSocketServer } = require('./ws/wsServer');
const { ensureSchema } = require('./db/migrate');
const { startExpirySweep } = require('./jobs/expireCommands');
const { startDeviceStatusMonitor, setBroadcast: setDeviceStatusBroadcast } = require('./jobs/monitorDeviceStatus');

const PORT = process.env.PORT || 3000;

// Expiry sweep (Task 5): flips timed-out commands (PENDING/DELIVERED/
// ACKNOWLEDGED past their expires_at) to EXPIRED.
const EXPIRY_SWEEP_INTERVAL_MS = 15_000;

// Device status monitor (Task 7b): detects recorder online/offline flips and
// broadcasts them to the pairing's controller.
const DEVICE_STATUS_INTERVAL_MS = 20_000;

const server = http.createServer(app);

// Attaching the WebSocket server wires commandService's broadcast hook (and
// recordingsRouter's) to the real broadcastToDevice (see wsServer.js). Reuse
// that same broadcastToDevice for the device status monitor so both jobs
// relay over the same live socket registry rather than a disconnected one.
const { broadcastToDevice } = attachWebSocketServer(server);
setDeviceStatusBroadcast(broadcastToDevice);

// Create the database schema if this is a brand-new database (e.g. a freshly
// provisioned hosted Postgres), then start. If schema setup fails, crash loudly
// rather than listening with a broken database that would 500 every request.
ensureSchema()
  .then(() => {
    startExpirySweep(EXPIRY_SWEEP_INTERVAL_MS);
    startDeviceStatusMonitor(DEVICE_STATUS_INTERVAL_MS);

    server.listen(PORT, () => {
      console.log(`record-backend listening on port ${PORT}`);
    });
  })
  .catch((err) => {
    console.error('Failed to initialize database schema on startup:', err);
    process.exit(1);
  });

module.exports = server;
