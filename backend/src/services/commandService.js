const { query } = require('../db/pool');

const COMMAND_TTL_MS = 120_000;

const VALID_TYPES = ['START_RECORDING', 'STOP_RECORDING'];
const VALID_STATES = ['PENDING', 'DELIVERED', 'ACKNOWLEDGED', 'EXECUTED', 'FAILED', 'EXPIRED'];

class NotFoundError extends Error {}
class ValidationError extends Error {}
class CommandExpiredError extends Error {}

// Injectable hook for Task 6's real FCM push. Defaults to a no-op so this
// task's logic never depends on fcmService existing. Task 6 wires in the
// real sender via `setSendCommand`, or a caller can pass a one-off `sendFn`
// to `createCommand` — neither requires editing the state machine below.
let sendCommand = async () => {};

function setSendCommand(fn) {
  sendCommand = fn;
}

async function logAudit(event, metadata) {
  await query(`INSERT INTO audit_log (event, metadata) VALUES ($1, $2)`, [
    event,
    JSON.stringify(metadata),
  ]);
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

  return command;
}

async function getCommand(commandId) {
  const result = await query('SELECT * FROM commands WHERE id = $1', [commandId]);
  return result.rows[0] || null;
}

async function transition(commandId, newState, opts = {}) {
  if (!VALID_STATES.includes(newState)) {
    throw new ValidationError(`invalid command state: ${newState}`);
  }

  const result = await query('SELECT * FROM commands WHERE id = $1', [commandId]);
  if (result.rows.length === 0) {
    throw new NotFoundError('unknown command');
  }

  let command = result.rows[0];

  if (command.state === 'EXPIRED') {
    throw new CommandExpiredError('command already expired');
  }

  if (new Date(command.expires_at).getTime() <= Date.now()) {
    const expiredResult = await query(
      `UPDATE commands SET state = 'EXPIRED', updated_at = now() WHERE id = $1 RETURNING *`,
      [commandId]
    );
    await logAudit('command.transitioned', {
      commandId,
      from: command.state,
      to: 'EXPIRED',
    });
    command = expiredResult.rows[0];
    throw new CommandExpiredError('command expired');
  }

  if (command.state === newState) {
    return command;
  }

  const failureReason = opts.failureReason != null ? opts.failureReason : null;

  const updateResult = await query(
    `UPDATE commands SET state = $1, failure_reason = $2, updated_at = now() WHERE id = $3 RETURNING *`,
    [newState, failureReason, commandId]
  );

  await logAudit('command.transitioned', {
    commandId,
    from: command.state,
    to: newState,
  });

  return updateResult.rows[0];
}

module.exports = {
  COMMAND_TTL_MS,
  createCommand,
  getCommand,
  transition,
  setSendCommand,
  NotFoundError,
  ValidationError,
  CommandExpiredError,
};
