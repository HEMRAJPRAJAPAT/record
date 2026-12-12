package tech.tequity.record.recorder.upload

import tech.tequity.record.recorder.recording.RecordingResult

/**
 * NOTE: this is a Task 5 placeholder seam, mirroring the pattern Task 4 used for
 * `CommandExecutor`. The full implementation — upload backed by `ApiService.uploadRecording`
 * with retry/backoff, per the plan's Task 6 ("Recording upload with retry") — is not implemented
 * yet.
 *
 * **Naming decision (resolves a conflict with Task 6's brief, recorded here so it survives to
 * Task 6's dispatch):** Task 6's brief specifies the final shape as a concrete, non-`open` class
 * literally named `RecordingUploader(private val api: ApiService, private val backoff: BackoffPolicy = BackoffPolicy())`.
 * That cannot simply replace this file, because this interface is implemented by a test double
 * (`CommandExecutorTest`'s private `FakeUploader : RecordingUploader`) — Kotlin classes are
 * `final` by default, so `FakeUploader` only compiles against `RecordingUploader` as long as it
 * stays an interface (or is explicitly made `open`, which is less idiomatic here).
 *
 * Decision: **`RecordingUploader` stays this interface, permanently** — it is `CommandExecutor`'s
 * (and `CommandExecutorHolder`'s) stable dependency type, with exactly this `upload(...)` method
 * signature, matching Task 6's brief method-for-method. Task 6's real, retry/backoff-backed
 * implementation must be given a **different class name** — e.g. `RetryingRecordingUploader` —
 * implementing this `RecordingUploader` interface, created in a new file (e.g.
 * `upload/RetryingRecordingUploader.kt`), rather than reusing the name `RecordingUploader` for
 * the concrete class. `CommandExecutorHolder`'s `NoopRecordingUploader` placeholder assignment is
 * then the only call site Task 6 needs to update, swapping it for
 * `RetryingRecordingUploader(api, backoff)` (or similar).
 */
interface RecordingUploader {
    suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?): Boolean
}
