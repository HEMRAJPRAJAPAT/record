const express = require('express');
const multer = require('multer');
const { query } = require('../db/pool');
const { deviceAuthMiddleware } = require('../auth/deviceAuth');
const pairingService = require('../services/pairingService');
const commandService = require('../services/commandService');
const storageService = require('../services/storageService');
const { validateBody, z } = require('../middleware/validate');

const router = express.Router();

// multipart/form-data fields arrive as strings (multer does not coerce
// types), so durationSeconds is validated/coerced from a numeric string.
//
// `recordings.duration_seconds` is an INTEGER column, so a fractional value
// (e.g. 12.5) would previously pass this schema and then fail the INSERT
// with a DB error - by which point the uploaded file had already been
// written to disk and was never cleaned up. Reject fractional input
// outright (rather than silently rounding it): durationSeconds is supposed
// to be the client's own measurement of a whole-second duration, so a
// fractional value indicates a bug in the caller that's worth surfacing as
// a 400 rather than quietly reinterpreting. Also cap it at
// MAX_RECORDING_DURATION_SECONDS (the same 2-hour bound storageService's
// upload-size comment reasons from), independent of the DB failing an
// out-of-range insert.
const uploadBodySchema = z.object({
  startCommandId: z.string().uuid(),
  stopCommandId: z.string().uuid().optional(),
  durationSeconds: z.coerce
    .number()
    .int('durationSeconds must be a whole number of seconds')
    .nonnegative()
    .max(
      storageService.MAX_RECORDING_DURATION_SECONDS,
      `durationSeconds must be at most ${storageService.MAX_RECORDING_DURATION_SECONDS}`
    )
    .optional(),
  stopReason: z.string().optional(),
});

// Upper bound on an uploaded recording's size, independent of the claimed
// `durationSeconds` metadata (which a client could lie about). Derived from
// MAX_RECORDING_DURATION_SECONDS (2 hours) at a generous compressed voice
// bitrate: typical mono voice recordings (AAC/Opus) run ~32-64 kbps, so 2
// hours tops out around 28.8-57.6 MB; 100 MB gives roughly 2x headroom over
// the 64 kbps case without opening the door to an unbounded in-memory
// buffer per upload.
const MAX_UPLOAD_BYTES = 100 * 1024 * 1024;

// Buffered in memory, then written to the database (file_data) — recordings
// here are short clips (MAX_RECORDING_DURATION_SECONDS caps them at 2 hours of
// audio), not large enough to justify streaming. `limits.fileSize` bounds how
// much memory a single upload can consume regardless of what durationSeconds
// claims.
const upload = multer({ storage: multer.memoryStorage(), limits: { fileSize: MAX_UPLOAD_BYTES } });

// Wraps upload.single('file') so a multer file-too-large error becomes an
// explicit 413 instead of falling through to a generic 500 (multer's own
// errors are passed to next(err) by default, which Express's default error
// handler turns into a 500).
function uploadSingleFile(req, res, next) {
  upload.single('file')(req, res, err => {
    if (err) {
      if (err instanceof multer.MulterError && err.code === 'LIMIT_FILE_SIZE') {
        return res.status(413).json({ error: 'file exceeds maximum allowed size' });
      }
      return next(err);
    }
    next();
  });
}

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

// Deliberately excludes file_data (the audio blob): callers that need the bytes
// fetch that column separately (see the download route), so metadata lookups
// and listings never load potentially large blobs into memory.
const RECORDING_COLUMNS =
  'id, pairing_id, start_command_id, stop_command_id, file_path, duration_seconds, size_bytes, status, stop_reason, created_at, completed_at';

async function getRecordingById(id) {
  const result = await query(`SELECT ${RECORDING_COLUMNS} FROM recordings WHERE id = $1`, [id]);
  return result.rows[0] || null;
}

router.post(
  '/',
  deviceAuthMiddleware('recorder'),
  uploadSingleFile,
  validateBody(uploadBodySchema),
  async (req, res, next) => {
    try {
      if (!req.file) {
        return res.status(400).json({ error: 'file is required' });
      }

      const { startCommandId, stopCommandId, durationSeconds, stopReason } = req.body;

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

      // The audio bytes are stored in the database (file_data), not on local
      // disk: the backend runs on a host with an ephemeral filesystem (Render),
      // where files written to disk are wiped on every restart/redeploy, which
      // would make recordings undownloadable. Storing them in the database — the
      // one durable store here — keeps them available. file_path keeps the
      // original filename for reference/naming only. There is no separate file to
      // orphan now, so a failed insert simply persists nothing (atomic).
      const result = await query(
        `INSERT INTO recordings
           (pairing_id, start_command_id, stop_command_id, file_path, file_data, duration_seconds, size_bytes, status, stop_reason, completed_at)
         VALUES ($1, $2, $3, $4, $5, $6, $7, 'completed', $8, now())
         RETURNING id, pairing_id, start_command_id, stop_command_id, file_path, duration_seconds, size_bytes, status, stop_reason, created_at, completed_at`,
        [
          pairing.id,
          startCommandId,
          stopCommandId || null,
          req.file.originalname || 'recording.m4a',
          req.file.buffer,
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
  }
);

router.get('/', deviceAuthMiddleware('controller'), async (req, res, next) => {
  try {
    const pairing = await pairingService.getActivePairingForDevice(req.device.id);
    if (!pairing) {
      // Unlike POST /api/commands (where an active pairing is a required
      // precondition for the action of delivering to a recorder), this is a
      // read of "your own records" — no active pairing and an active
      // pairing with zero recordings look identical to the client, and
      // REST convention treats an empty authorized collection as 200 [],
      // not an error. This also means a controller that later unpairs
      // doesn't lose the ability to call this endpoint without an error.
      return res.status(200).json([]);
    }

    const result = await query(
      `SELECT ${RECORDING_COLUMNS} FROM recordings WHERE pairing_id = $1 ORDER BY created_at DESC`,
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

    // The bytes live in the database (recordings.file_data). getRecordingById
    // returns the row without that (potentially large) column, so fetch it here
    // only for the actual download.
    const fileResult = await query('SELECT file_data FROM recordings WHERE id = $1', [recording.id]);
    const fileData = fileResult.rows[0] && fileResult.rows[0].file_data;
    if (!fileData) {
      return res.status(404).json({ error: 'recording has no file' });
    }

    res.status(200);
    res.setHeader('Content-Type', 'application/octet-stream');
    res.send(fileData);
  } catch (err) {
    next(err);
  }
});

module.exports = router;
module.exports.setBroadcast = setBroadcast;
module.exports.MAX_UPLOAD_BYTES = MAX_UPLOAD_BYTES;
