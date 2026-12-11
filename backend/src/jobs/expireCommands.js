const { query } = require('../db/pool');
const commandService = require('../services/commandService');

// Commands that are still in flight and could therefore be expired. Terminal
// states (EXECUTED/FAILED) and EXPIRED itself are never selected.
const EXPIRABLE_STATES = ['PENDING', 'DELIVERED', 'ACKNOWLEDGED'];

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
      // transition(id, 'EXPIRED') only throws CommandExpiredError after it has
      // flipped the row: an already-EXPIRED row hits the no-op guard first.
      if (err instanceof commandService.CommandExpiredError) {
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
  // Overlap guard: if a previous tick's sweep is still in flight (e.g. a
  // slow query, or an interval shorter than a sweep can reliably complete
  // in), skip this tick entirely rather than starting a second concurrent
  // sweep. Without this, overlapping sweeps can accumulate a backlog of
  // in-flight queries against the same rows under a short interval.
  let running = false;
  let currentRun = Promise.resolve();
  const timer = setInterval(() => {
    if (running) {
      return;
    }
    running = true;
    currentRun = sweepExpiredCommands()
      .catch(err => {
        console.error('expiry sweep failed:', err);
      })
      .finally(() => {
        running = false;
      });
  }, intervalMs);

  return {
    // Async: clears the timer (no further ticks will start) and also waits
    // out any tick that was already in flight at the moment stop() was
    // called. Without this, a caller that stops the sweep and immediately
    // does something time-sensitive (e.g. inserting a fresh row that must
    // never be swept) can still race a stray already-started sweep that
    // finishes just after stop() returns.
    async stop() {
      clearInterval(timer);
      await currentRun;
    },
  };
}

module.exports = { sweepExpiredCommands, startExpirySweep };
