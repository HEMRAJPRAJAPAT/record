const { pool } = require('../src/db/pool');

afterAll(async () => {
  await pool.end();
});

test('the pool has an error listener registered', () => {
  // Without this, an idle-client error (e.g. a Postgres restart or a
  // network blip) is a Node EventEmitter 'error' event with zero
  // listeners, which Node rethrows as an uncaughtException and crashes the
  // whole process.
  expect(pool.listenerCount('error')).toBeGreaterThan(0);
});

test('emitting a synthetic idle-client error on the pool does not crash the process', () => {
  // A real pool-level 'error' event (triggered by an actual idle client
  // socket failure) isn't practical to force deterministically in a unit
  // test, but emitting one directly exercises the same EventEmitter
  // behavior the fix guards against: with the listener in place, this must
  // not throw / become an unhandled exception.
  expect(() => {
    pool.emit('error', new Error('simulated idle client error'));
  }).not.toThrow();
});
