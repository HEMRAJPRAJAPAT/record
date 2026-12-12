package tech.tequity.record.recorder.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Repeatedly invokes [onTick] on a fixed interval until [stop] is called, used to drive the
 * recorder's periodic heartbeat to the backend while remote control is enabled.
 *
 * [clock] is injected so tests can drive ticking via virtual time instead of waiting on real
 * wall-clock delays. [scope] is injected for the same reason: a test can pass its `TestScope` so
 * that this scheduler's internal [delay] calls are governed by that scope's `TestCoroutineScheduler`
 * (and therefore advanced by `advanceTimeBy`) rather than real wall-clock time.
 */
class HeartbeatScheduler(
    private val intervalMs: Long = 30_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    private var job: Job? = null

    /** Starts invoking [onTick] every [intervalMs], cancelling any previously started loop. */
    fun start(onTick: suspend () -> Unit) {
        stop()
        job = scope.launch {
            var nextTick = clock() + intervalMs
            while (isActive) {
                delay((nextTick - clock()).coerceAtLeast(0))
                if (!isActive) break
                onTick()
                nextTick += intervalMs
            }
        }
    }

    /** Stops invoking the callback registered via [start]. Safe to call if not started. */
    fun stop() {
        job?.cancel()
        job = null
    }
}
