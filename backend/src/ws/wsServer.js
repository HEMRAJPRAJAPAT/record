const { WebSocketServer } = require('ws');
const { query } = require('../db/pool');
const { hashToken } = require('../auth/deviceAuth');
const commandService = require('../services/commandService');
const recordingsRouter = require('../routes/recordings');

const UNAUTHORIZED_CLOSE_CODE = 4401;

// Attaches a WebSocket endpoint at `/ws` to an existing http.Server, and
// wires commandService's broadcast hook to it so that command transitions
// are relayed live to the pairing's controller device.
//
// Returns { broadcastToDevice(deviceId, message) } so callers (and tests)
// can also push messages directly (e.g. recording.created).
function attachWebSocketServer(httpServer) {
  const wss = new WebSocketServer({ noServer: true });

  // deviceId -> Set<WebSocket>. A device can have more than one live
  // connection (e.g. reconnect race), so fan out to all of them.
  const socketsByDevice = new Map();

  function addSocket(deviceId, ws) {
    let set = socketsByDevice.get(deviceId);
    if (!set) {
      set = new Set();
      socketsByDevice.set(deviceId, set);
    }
    set.add(ws);
  }

  function removeSocket(deviceId, ws) {
    const set = socketsByDevice.get(deviceId);
    if (!set) return;
    set.delete(ws);
    if (set.size === 0) {
      socketsByDevice.delete(deviceId);
    }
  }

  function broadcastToDevice(deviceId, message) {
    const set = socketsByDevice.get(deviceId);
    if (!set || set.size === 0) return;
    const payload = JSON.stringify(message);
    for (const ws of set) {
      if (ws.readyState === ws.OPEN) {
        ws.send(payload);
      }
    }
  }

  httpServer.on('upgrade', (request, socket, head) => {
    let pathname;
    try {
      pathname = new URL(request.url, 'http://localhost').pathname;
    } catch (err) {
      socket.destroy();
      return;
    }

    if (pathname !== '/ws') {
      socket.destroy();
      return;
    }

    wss.handleUpgrade(request, socket, head, ws => {
      wss.emit('connection', ws, request);
    });
  });

  wss.on('connection', async (ws, request) => {
    // Node's EventEmitter rethrows an 'error' event that has zero
    // listeners, which would crash the whole process on a single flaky
    // client (protocol violation, abrupt network reset, etc.). Register
    // this immediately, before any `await`, so there is never a window
    // where an errored socket has no listener.
    ws.on('error', () => {
      // Swallow: the socket is torn down by the underlying 'ws' library on
      // error (a subsequent 'close' event, if any, still runs
      // removeSocket). Nothing else to do here — just prevent the crash.
    });

    try {
      const url = new URL(request.url, 'http://localhost');
      const token = url.searchParams.get('token');

      if (!token) {
        ws.close(UNAUTHORIZED_CLOSE_CODE, 'missing token');
        return;
      }

      const tokenHash = hashToken(token);

      let result;
      try {
        result = await query('SELECT id, role FROM devices WHERE token_hash = $1', [tokenHash]);
      } catch (err) {
        // Collapsed into the same 4401 "invalid token" close as a
        // genuinely bad token: unlike the HTTP middleware (which can
        // return a distinct 500), a WebSocket close code has no
        // equivalent "the server broke" signal separate from
        // "unauthorized", so a DB failure here is intentionally treated
        // the same as an unauthenticated connection rather than left to
        // hang.
        ws.close(UNAUTHORIZED_CLOSE_CODE, 'invalid token');
        return;
      }

      if (result.rows.length === 0) {
        ws.close(UNAUTHORIZED_CLOSE_CODE, 'invalid token');
        return;
      }

      const device = result.rows[0];

      // The socket may already have been closed (e.g. client disconnected)
      // while the token lookup above was in flight.
      if (ws.readyState !== ws.OPEN) {
        return;
      }

      ws.deviceId = device.id;
      addSocket(device.id, ws);

      ws.on('close', () => {
        removeSocket(device.id, ws);
      });
    } catch (err) {
      // Widen coverage beyond the DB query above: an unexpected throw from
      // hashToken (or anything else in this handler) must never surface
      // as an unhandled rejection, since this is an async event-listener
      // callback with no caller to catch it.
      try {
        ws.close(UNAUTHORIZED_CLOSE_CODE, 'invalid token');
      } catch (closeErr) {
        // Socket may already be closed/closing; nothing more to do.
      }
    }
  });

  commandService.setBroadcast(broadcastToDevice);
  recordingsRouter.setBroadcast(broadcastToDevice);

  return { broadcastToDevice };
}

module.exports = { attachWebSocketServer, UNAUTHORIZED_CLOSE_CODE };
