const { query } = require('../db/pool');
const commandService = require('../services/commandService');

// Commands that are still in flight and could therefore be expired. Terminal
// states (EXECUTED/FAILED) and EXPIRED itself are never selected.
const EXPIRABLE_STATES = ['PENDING', 'DELIVERED', 'ACKNOWLEDGED'];

// transition() flips an expired row to EXPIRED and then throws
// CommandExpiredError with this exact message. A CommandExpiredError with
// 'command already expired' means a concurrent writer flipped it first and is
// already counted by that writer, so it must not be counted here.
const FLIPPED_MESSAGE = 'command expired';

async function sweepExpiredCommands() {
  const result = await query(
    `SELECT id FROM commands
     WHERE expires_at < now() AND state = ANY($1::command_state[])`,
    [EXPIRABLE_STATES]
  );

  let flipped = 0;
  for (const row of result.rows) {
    try {
      await commandService.transition(row.id, 'EXPIRED');
    } catch (err) {
      if (err instanceof commandService.CommandExpiredError && err.message === FLIPPED_MESSAGE) {
        flipped += 1;
        continue;
      }
      // Any other failure on one row should not stop the sweep of the rest.
      console.error(`expiry sweep failed for command ${row.id}:`, err);
      continue;
    }
    // transition() returned normally: the row was already terminal (or had
    // been moved to a terminal state concurrently), so nothing was flipped.
  }
  return flipped;
}

function startExpirySweep(intervalMs) {
  const timer = setInterval(() => {
    sweepExpiredCommands().catch(err => {
      console.error('expiry sweep failed:', err);
    });
  }, intervalMs);

  return {
    stop() {
      clearInterval(timer);
    },
  };
}

module.exports = { sweepExpiredCommands, startExpirySweep };
