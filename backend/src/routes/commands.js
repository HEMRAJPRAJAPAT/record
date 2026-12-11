const express = require('express');
const { query } = require('../db/pool');
const { deviceAuthMiddleware } = require('../auth/deviceAuth');
const pairingService = require('../services/pairingService');
const commandService = require('../services/commandService');
const { validateBody, z } = require('../middleware/validate');

const router = express.Router();

const VALID_TYPES = ['START_RECORDING', 'STOP_RECORDING'];
const VALID_STATES = ['PENDING', 'DELIVERED', 'ACKNOWLEDGED', 'EXECUTED', 'FAILED', 'EXPIRED'];

const createCommandSchema = z.object({
  type: z.enum(VALID_TYPES),
});

const transitionSchema = z.object({
  state: z.enum(VALID_STATES),
  failureReason: z.string().optional().nullable(),
});

function toResponse(command) {
  return {
    commandId: command.id,
    pairingId: command.pairing_id,
    type: command.type,
    state: command.state,
    failureReason: command.failure_reason,
    createdAt: command.created_at,
    updatedAt: command.updated_at,
    expiresAt: command.expires_at,
  };
}

async function getPairingById(pairingId) {
  const result = await query('SELECT * FROM pairings WHERE id = $1', [pairingId]);
  return result.rows[0] || null;
}

router.post(
  '/',
  deviceAuthMiddleware('controller'),
  validateBody(createCommandSchema),
  async (req, res, next) => {
    try {
      const { type } = req.body;

      const pairing = await pairingService.getActivePairingForDevice(req.device.id);
      if (!pairing) {
        return res.status(403).json({ error: 'no active pairing' });
      }

      const command = await commandService.createCommand(pairing.id, type);
      res.status(201).json({
        commandId: command.id,
        state: command.state,
        expiresAt: command.expires_at,
      });
    } catch (err) {
      if (err instanceof commandService.ValidationError) {
        return res.status(400).json({ error: err.message });
      }
      next(err);
    }
  }
);

router.patch(
  '/:id',
  deviceAuthMiddleware('recorder'),
  validateBody(transitionSchema),
  async (req, res, next) => {
    try {
      const { id } = req.params;
      const { state, failureReason } = req.body;

      // PENDING (reached only at creation) and EXPIRED (reached only by the
      // internal sweep) are never valid PATCH targets for an external
      // caller - a client PATCHing either of these is necessarily trying to
      // force a transition that only the backend itself is allowed to make.
      if (state === 'PENDING' || state === 'EXPIRED') {
        return res.status(400).json({ error: `cannot PATCH a command to state ${state}` });
      }

      const command = await commandService.getCommand(id);
      if (!command) {
        return res.status(404).json({ error: 'command not found' });
      }

      const pairing = await getPairingById(command.pairing_id);
      if (!pairing || pairing.recorder_device_id !== req.device.id) {
        return res.status(403).json({ error: 'not party to this pairing' });
      }

      const updated = await commandService.transition(id, state, { failureReason });
      res.status(200).json(toResponse(updated));
    } catch (err) {
      if (err instanceof commandService.CommandExpiredError) {
        return res.status(410).json({ error: 'command expired' });
      }
      if (err instanceof commandService.ValidationError) {
        return res.status(400).json({ error: err.message });
      }
      if (err instanceof commandService.NotFoundError) {
        return res.status(404).json({ error: 'command not found' });
      }
      next(err);
    }
  }
);

router.get('/:id', deviceAuthMiddleware(), async (req, res, next) => {
  try {
    const { id } = req.params;

    const command = await commandService.getCommand(id);
    if (!command) {
      return res.status(404).json({ error: 'command not found' });
    }

    const pairing = await getPairingById(command.pairing_id);
    const isParty =
      pairing &&
      (pairing.recorder_device_id === req.device.id || pairing.controller_device_id === req.device.id);

    if (!isParty) {
      return res.status(403).json({ error: 'not party to this pairing' });
    }

    res.status(200).json(toResponse(command));
  } catch (err) {
    next(err);
  }
});

module.exports = router;
