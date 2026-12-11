const express = require('express');
const { query } = require('../db/pool');
const { generateToken, hashToken, deviceAuthMiddleware } = require('../auth/deviceAuth');

const router = express.Router();

const VALID_ROLES = ['controller', 'recorder'];

router.post('/register', async (req, res, next) => {
  try {
    const { role } = req.body || {};
    if (!VALID_ROLES.includes(role)) {
      return res.status(400).json({ error: 'invalid role' });
    }

    const deviceToken = generateToken();
    const tokenHash = hashToken(deviceToken);

    const result = await query(
      'INSERT INTO devices (role, token_hash) VALUES ($1, $2) RETURNING id',
      [role, tokenHash]
    );

    const deviceId = result.rows[0].id;

    res.status(201).json({ deviceId, deviceToken });
  } catch (err) {
    next(err);
  }
});

router.post('/heartbeat', deviceAuthMiddleware(), async (req, res, next) => {
  try {
    await query('UPDATE devices SET last_seen_at = now() WHERE id = $1', [req.device.id]);
    res.status(204).end();
  } catch (err) {
    next(err);
  }
});

router.post('/fcm-token', deviceAuthMiddleware('recorder'), async (req, res, next) => {
  try {
    const { fcmToken } = req.body || {};
    await query('UPDATE devices SET fcm_token = $1 WHERE id = $2', [fcmToken, req.device.id]);
    res.status(204).end();
  } catch (err) {
    next(err);
  }
});

module.exports = router;
