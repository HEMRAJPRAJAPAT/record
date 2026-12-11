const express = require('express');
const multer = require('multer');
const { query } = require('../db/pool');
const { deviceAuthMiddleware } = require('../auth/deviceAuth');
const pairingService = require('../services/pairingService');
const commandService = require('../services/commandService');
const storageService = require('../services/storageService');

const router = express.Router();

// Buffered in memory, then handed to storageService.save — recordings here
// are short clips (MAX_RECORDING_DURATION_SECONDS caps them at 2 hours of
// audio), not large enough to justify streaming straight to disk.
const upload = multer({ storage: multer.memoryStorage() });

// Injectable hook for relaying `recording.created` to the pairing's
// controller over WebSocket, mirroring commandService's setBroadcast/
// setSendCommand pattern (see services/commandService.js). Defaults to a
// no-op so this module has no hard dependency on a WebSocket server being
// attached (e.g. plain route tests).
let broadcastToDevice = () => {};

function setBroadcast(fn) {
  broadcastToDevice = fn;
}

function toListResponse(recording) {
  return {
    id: recording.id,
    status: recording.status,
    durationSeconds: recording.duration_seconds,
    stopReason: recording.stop_reason,
    createdAt: recording.created_at,
  };
}

async function getRecordingById(id) {
  const result = await query('SELECT * FROM recordings WHERE id = $1', [id]);
  return result.rows[0] || null;
}

router.post('/', deviceAuthMiddleware('recorder'), upload.single('file'), async (req, res, next) => {
  try {
    if (!req.file) {
      return res.status(400).json({ error: 'file is required' });
    }

    const { startCommandId, stopCommandId, durationSeconds, stopReason } = req.body || {};

    const pairing = await pairingService.getActivePairingForDevice(req.device.id);
    if (!pairing) {
      return res.status(403).json({ error: 'no active pairing' });
    }

    const startCommand = startCommandId ? await commandService.getCommand(startCommandId) : null;
    if (!startCommand || startCommand.pairing_id !== pairing.id) {
      return res.status(403).json({ error: 'startCommandId does not belong to this pairing' });
    }

    if (stopCommandId) {
      const stopCommand = await commandService.getCommand(stopCommandId);
      if (!stopCommand || stopCommand.pairing_id !== pairing.id) {
        return res.status(403).json({ error: 'stopCommandId does not belong to this pairing' });
      }
    }

    const filePath = await storageService.save(req.file.buffer, req.file.originalname);

    const result = await query(
      `INSERT INTO recordings
         (pairing_id, start_command_id, stop_command_id, file_path, duration_seconds, size_bytes, status, stop_reason, completed_at)
       VALUES ($1, $2, $3, $4, $5, $6, 'completed', $7, now())
       RETURNING *`,
      [
        pairing.id,
        startCommandId,
        stopCommandId || null,
        filePath,
        durationSeconds != null ? Number(durationSeconds) : null,
        req.file.size,
        stopReason || null,
      ]
    );

    const recording = result.rows[0];

    if (pairing.controller_device_id) {
      try {
        broadcastToDevice(pairing.controller_device_id, {
          type: 'recording.created',
          recordingId: recording.id,
          status: recording.status,
        });
      } catch (err) {
        // A broadcast failure must never undo the upload that already
        // completed successfully.
      }
    }

    res.status(201).json({ recordingId: recording.id, status: recording.status });
  } catch (err) {
    next(err);
  }
});

router.get('/', deviceAuthMiddleware('controller'), async (req, res, next) => {
  try {
    const pairing = await pairingService.getActivePairingForDevice(req.device.id);
    if (!pairing) {
      return res.status(403).json({ error: 'no active pairing' });
    }

    const result = await query(
      'SELECT * FROM recordings WHERE pairing_id = $1 ORDER BY created_at DESC',
      [pairing.id]
    );

    res.status(200).json(result.rows.map(toListResponse));
  } catch (err) {
    next(err);
  }
});

router.get('/:id/file', deviceAuthMiddleware('controller'), async (req, res, next) => {
  try {
    const recording = await getRecordingById(req.params.id);
    if (!recording) {
      return res.status(404).json({ error: 'recording not found' });
    }

    const pairing = await pairingService.getActivePairingForDevice(req.device.id);
    if (!pairing || pairing.id !== recording.pairing_id) {
      return res.status(403).json({ error: 'not party to this pairing' });
    }

    if (!recording.file_path) {
      return res.status(404).json({ error: 'recording has no file' });
    }

    res.status(200);
    res.setHeader('Content-Type', 'application/octet-stream');
    const stream = storageService.read(recording.file_path);
    stream.on('error', next);
    stream.pipe(res);
  } catch (err) {
    next(err);
  }
});

module.exports = router;
module.exports.setBroadcast = setBroadcast;
