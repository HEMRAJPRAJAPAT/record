package tech.tequity.record.recorder.upload

import tech.tequity.record.recorder.recording.RecordingResult

/**
 * NOTE: this is a Task 5 placeholder seam, mirroring the pattern Task 4 used for
 * `CommandExecutor`. The full implementation — a `RecordingUploader` backed by
 * `ApiService.uploadRecording` with retry/backoff, per the plan's Task 6 ("Recording upload with
 * retry") — is not implemented yet.
 *
 * Task 6's brief specifies the final shape as a concrete class:
 * `class RecordingUploader(private val api: ApiService, private val backoff: BackoffPolicy = BackoffPolicy())`
 * with this exact `upload(...)` method signature. `CommandExecutor` here only depends on the
 * *type* `RecordingUploader` and this method signature — it does not care whether that type is
 * an interface (as it is now) or a concrete class (as Task 6's brief specifies) — so Task 6 can
 * replace this interface in-place with that concrete class and nothing in `CommandExecutor`
 * needs to change. The only thing that depends on this being an interface today is
 * `CommandExecutorTest`'s `FakeUploader`, which is a Task 5 test file Task 6 does not need to
 * touch.
 */
interface RecordingUploader {
    suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?): Boolean
}
