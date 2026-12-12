const express = require('express');
const { deviceAuthMiddleware } = require('../auth/deviceAuth');
const pairingService = require('../services/pairingService');
const { validateBody, z } = require('../middleware/validate');

const router = express.Router();

const claimSchema = z.object({
  pairingCode: z.string().regex(/^\d{6}$/, 'pairingCode must be a 6-digit code'),
});

const unpairSchema = z.object({
  pairingId: z.string().uuid(),
});

router.post('/start', deviceAuthMiddleware('recorder'), async (req, res, next) => {
  try {
    const { pairingCode, expiresAt } = await pairingService.startPairing(req.device.id);
    res.status(201).json({ pairingCode, expiresAt });
  } catch (err) {
    next(err);
  }
});

router.post(
  '/claim',
  deviceAuthMiddleware('controller'),
  validateBody(claimSchema),
  async (req, res, next) => {
    try {
      const { pairingCode } = req.body;
      const pairing = await pairingService.claimPairing(req.device.id, pairingCode);
      res.status(200).json({
        pairingId: pairing.id,
        status: pairing.status,
        // Matches GET /me's field name (and the Android PairingInfo DTO, which both the
        // controller and recorder apps share) so callers don't need a different shape depending
        // on which endpoint they hit.
        counterpartDeviceId: pairing.recorder_device_id,
      });
    } catch (err) {
      if (err instanceof pairingService.NotFoundError) {
        return res.status(404).json({ error: 'unknown pairing code' });
      }
      if (err instanceof pairingService.ExpiredError) {
        return res.status(410).json({ error: 'pairing code expired' });
      }
      if (err instanceof pairingService.ConflictError) {
        return res.status(409).json({ error: 'device already has an active pairing' });
      }
      next(err);
    }
  }
);

router.get('/me', deviceAuthMiddleware(), async (req, res, next) => {
  try {
    const pairing = await pairingService.getActivePairingForDevice(req.device.id);
    if (!pairing) {
      return res.status(404).json({ error: 'no active pairing' });
    }

    const counterpartDeviceId =
      req.device.id === pairing.recorder_device_id
        ? pairing.controller_device_id
        : pairing.recorder_device_id;

    res.status(200).json({
      pairingId: pairing.id,
      status: pairing.status,
      counterpartDeviceId,
    });
  } catch (err) {
    next(err);
  }
});

router.post(
  '/unpair',
  deviceAuthMiddleware(),
  validateBody(unpairSchema),
  async (req, res, next) => {
    try {
      const { pairingId } = req.body;
      const pairing = await pairingService.unpair(req.device.id, pairingId);
      res.status(200).json({ pairingId: pairing.id, status: pairing.status });
    } catch (err) {
      if (err instanceof pairingService.NotFoundError) {
        return res.status(404).json({ error: 'pairing not found' });
      }
      if (err instanceof pairingService.ForbiddenError) {
        return res.status(403).json({ error: 'not party to this pairing' });
      }
      next(err);
    }
  }
);

module.exports = router;
