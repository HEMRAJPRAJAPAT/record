const { query } = require('../db/pool');
const fcmService = require('./fcmService');
const { logAudit } = require('./auditService');

const COMMAND_TTL_MS = 120_000;

const VALID_TYPES = ['START_RECORDING', 'STOP_RECORDING'];
const VALID_STATES = ['PENDING', 'DELIVERED', 'ACKNOWLEDGED', 'EXECUTED', 'FAILED', 'EXPIRED'];

class NotFoundError extends Error {}
class ValidationError extends Error {}
class CommandExpiredError extends Error {}

async function getRecorderFcmToken(pairingId) {
  const result = await query(
    `SELECT d.fcm_token
     FROM pairings p
     JOIN devices d ON d.id = p.recorder_device_id
     WHERE p.id = $1`,
    [pairingId]
  );
  return result.rows[0] ? result.rows[0].fcm_token : null;
}

async function deliverViaFcm(command) {
  const fcmToken = await getRecorderFcmToken(command.pairing_id);

  if (!fcmToken) {
    // No registered push target for this recorder (e.g. it never called
    // POST /api/devices/fcm-token). This is a permanently-undeliverable
    // condition known synchronously, the same category as a rejected/stale
    // token — treat it identically: FAILED with a specific reason, so it's
    // never confused with an EXPIRED command that genuinely never got a
    // response.
    await transition(command.id, 'FAILED', {
      failureReason: 'no fcm_token registered for recorder',
    });
    return;
  }

  const result = await fcmService.sendCommand(fcmToken, {
    commandId: command.id,
    type: command.type,
  });

  if (result.success) {
    await transition(command.id, 'DELIVERED');
  } else {
    await transition(command.id, 'FAILED', { failureReason: result.error });
  }
}

// Injectable hook for the real FCM push. Defaults to the real
// fcmService-backed sender (`deliverViaFcm`, above); `setSendCommand` lets a
// caller override it globally (e.g. in tests), and `createCommand`'s
// optional `sendFn` param lets a caller override it per-call — neither
// requires editing the state machine below.
let sendCommand = deliverViaFcm;

function setSendCommand(fn) {
  sendCommand = fn;
}

// Injectable hook for relaying live status to the pairing's controller over
// WebSocket (see ../ws/wsServer.js, which calls setBroadcast with its real
// broadcastToDevice). Defaults to a no-op so this module has no hard
// dependency on the `ws` library or on a WebSocket server being attached
// (e.g. plain unit tests of commandService, or routes that never wire one).
let broadcastToDevice = () => {};

function setBroadcast(fn) {
  broadcastToDevice = fn;
}

async function notifyCommandUpdated(pairingId, commandId, state, failureReason) {
  try {
    const pairingResult = await query(
      'SELECT controller_device_id FROM pairings WHERE id = $1',
      [pairingId]
    );
    const controllerDeviceId = pairingResult.rows[0] && pairingResult.rows[0].controller_device_id;
    if (!controllerDeviceId) {
      return;
    }

    const message = { type: 'command.updated', commandId, state };
    if (failureReason) {
      message.failureReason = failureReason;
    }
    broadcastToDevice(controllerDeviceId, message);
  } catch (err) {
    // A broadcast failure (bad DB lookup, socket error, etc.) must never
    // break the transition that already committed successfully.
  }
}

async function createCommand(pairingId, type, sendFn = sendCommand) {
  if (!VALID_TYPES.includes(type)) {
    throw new ValidationError(`invalid command type: ${type}`);
  }

  const expiresAt = new Date(Date.now() + COMMAND_TTL_MS);

  const result = await query(
    `INSERT INTO commands (pairing_id, type, state, expires_at)
     VALUES ($1, $2, 'PENDING', $3)
     RETURNING *`,
    [pairingId, type, expiresAt]
  );

  const command = result.rows[0];

  await logAudit('command.created', { commandId: command.id, pairingId, type });

  // Swallow sender failures: command creation itself succeeded, and the
  // actual delivery mechanism is not this task's concern.
  try {
    await sendFn(command);
  } catch (err) {
    // intentionally ignored here; Task 6 owns retry/error semantics for sends
  }

  // sendFn (deliverViaFcm by default) may have already transitioned this
  // command to DELIVERED/FAILED - and broadcast that over the WebSocket -
  // by the time we get here. Re-read the row so the HTTP response reports
  // the command's actual current state rather than the stale PENDING row
  // captured at INSERT time; otherwise the WS `command.updated` message can
  // arrive before, and then disagree with, this response.
  const current = await getCommand(command.id);
  return current || command;
}

async function getCommand(commandId) {
  const result = await query('SELECT * FROM commands WHERE id = $1', [commandId]);
  return result.rows[0] || null;
}

const TERMINAL_STATES = ['EXECUTED', 'FAILED'];
const MAX_TRANSITION_ATTEMPTS = 5;

// Explicit forward ordering of the state machine: PENDING < DELIVERED <
// ACKNOWLEDGED < {EXECUTED, FAILED, EXPIRED} (the three terminal states all
// share the highest rank - which one a command lands in doesn't make it
// more or less "final" than another). Used by transition() below to make
// every transition forward-only: moving to a same-or-lower rank than the
// command's current state (other than the same-state no-op, handled
// earlier) is always a no-op, never a write, never a broadcast, never an
// error. This closes a real race: the backend's own transition(DELIVERED)
// call (after an FCM send completes) can land after a faster recorder's
// ACKNOWLEDGED PATCH, and must not regress the command backward.
const STATE_RANK = {
  PENDING: 0,
  DELIVERED: 1,
  ACKNOWLEDGED: 2,
  EXECUTED: 3,
  FAILED: 3,
  EXPIRED: 3,
};

async function transition(commandId, newState, opts = {}) {
  if (!VALID_STATES.includes(newState)) {
    throw new ValidationError(`invalid command state: ${newState}`);
  }

  const failureReason = opts.failureReason != null ? opts.failureReason : null;

  for (let attempt = 0; attempt < MAX_TRANSITION_ATTEMPTS; attempt++) {
    const command = await getCommand(commandId);
    if (!command) {
      throw new NotFoundError('unknown command');
    }

    // True no-op: repeating the command's current state is never an error
    // and never writes an audit row, regardless of expiry or terminality.
    // This must be checked before anything else, including expiry, so a
    // redelivered/retried PATCH for an already-applied transition can never
    // be mistaken for a fresh expiry.
    if (command.state === newState) {
      return command;
    }

    // Once a command has reached a terminal state (EXECUTED/FAILED), no
    // further transition is ever applied — including a forced expiry. A
    // late PATCH (e.g. a redelivered push arriving after TTL, requesting a
    // *different* state than the terminal one) is treated as a no-op that
    // simply reports the terminal state, never silently overwriting it.
    if (TERMINAL_STATES.includes(command.state)) {
      return command;
    }

    if (command.state === 'EXPIRED') {
      throw new CommandExpiredError('command already expired');
    }

    if (new Date(command.expires_at).getTime() <= Date.now()) {
      // Compare-and-swap: only the writer that observes the expected prior
      // state is allowed to commit the EXPIRED transition and its audit
      // row. A concurrent writer that lost the race retries and re-reads,
      // picking up whatever the winner committed.
      const expiredResult = await query(
        `UPDATE commands SET state = 'EXPIRED', updated_at = now()
         WHERE id = $1 AND state = $2
         RETURNING *`,
        [commandId, command.state]
      );

      if (expiredResult.rowCount === 1) {
        await logAudit('command.transitioned', {
          commandId,
          from: command.state,
          to: 'EXPIRED',
        });
        await notifyCommandUpdated(command.pairing_id, commandId, 'EXPIRED', null);
        throw new CommandExpiredError('command expired');
      }

      continue; // lost the race; re-read and re-evaluate
    }

    // Forward-only guard: a transition to a same-or-lower rank than the
    // command's current state (e.g. ACKNOWLEDGED -> DELIVERED, or a stale
    // DELIVERED landing after ACKNOWLEDGED already applied) is a silent
    // no-op - never written, never audited, never broadcast - rather than
    // regressing the command backward.
    if (STATE_RANK[newState] <= STATE_RANK[command.state]) {
      return command;
    }

    // Compare-and-swap the real transition too, so two concurrent callers
    // racing to apply the same (or different) transition can never both
    // succeed and both write an audit row.
    const updateResult = await query(
      `UPDATE commands SET state = $1, failure_reason = $2, updated_at = now()
       WHERE id = $3 AND state = $4
       RETURNING *`,
      [newState, failureReason, commandId, command.state]
    );

    if (updateResult.rowCount === 1) {
      await logAudit('command.transitioned', {
        commandId,
        from: command.state,
        to: newState,
      });
      await notifyCommandUpdated(command.pairing_id, commandId, newState, failureReason);
      return updateResult.rows[0];
    }

    // Lost the race to a concurrent writer; loop back, re-read the fresh
    // row, and let the no-op/terminal/expiry checks above decide what to
    // do with whatever state it landed in.
  }

  // Exhausted retries under heavy contention: report current state rather
  // than erroring, since by now the state machine's invariants (no-op,
  // terminal, expiry) all would have resolved a settled row.
  const finalCommand = await getCommand(commandId);
  if (!finalCommand) {
    throw new NotFoundError('unknown command');
  }
  return finalCommand;
}

module.exports = {
  COMMAND_TTL_MS,
  createCommand,
  getCommand,
  transition,
  setSendCommand,
  setBroadcast,
  NotFoundError,
  ValidationError,
  CommandExpiredError,
};
