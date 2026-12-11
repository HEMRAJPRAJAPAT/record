const crypto = require('crypto');
const { query } = require('../db/pool');

function generateToken() {
  return crypto.randomBytes(32).toString('base64url');
}

function hashToken(token) {
  return crypto.createHash('sha256').update(token).digest('hex');
}

function deviceAuthMiddleware(requiredRole) {
  return async function (req, res, next) {
    const authHeader = req.headers.authorization || '';
    const match = authHeader.match(/^Bearer (.+)$/);
    if (!match) {
      return res.status(401).json({ error: 'missing or invalid token' });
    }
    const token = match[1];
    const tokenHash = hashToken(token);

    let result;
    try {
      result = await query('SELECT id, role FROM devices WHERE token_hash = $1', [tokenHash]);
    } catch (err) {
      return next(err);
    }

    if (result.rows.length === 0) {
      return res.status(401).json({ error: 'missing or invalid token' });
    }

    const device = result.rows[0];

    if (requiredRole && device.role !== requiredRole) {
      return res.status(403).json({ error: 'role mismatch' });
    }

    req.device = { id: device.id, role: device.role };
    next();
  };
}

module.exports = { generateToken, hashToken, deviceAuthMiddleware };
