package tech.tequity.record.recorder.upload

/**
 * Configures [RetryingRecordingUploader]'s retry behavior: up to [maxRetries] attempts total,
 * waiting [initialDelayMs] (doubling after each failed attempt) between attempts.
 */
data class BackoffPolicy(val maxRetries: Int = 5, val initialDelayMs: Long = 2_000)
