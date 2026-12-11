# Recorder App Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the Kotlin Android app that runs on the recorder phone: one-time setup (permission + "allow remote recording"), receives commands via FCM, records audio with the mandatory notification and privacy indicator, auto-stops at the duration cap, and uploads recordings to the backend.

**Architecture:** A `common` Gradle module holds the shared network client and models (reused by the controller app). The `recorder` module adds a long-lived foreground service that stays alive while remote control is enabled, an `FirebaseMessagingService` that receives and deduplicates commands, and a recording/upload pipeline driven by those commands.

**Tech Stack:** Kotlin, Jetpack (ViewModel, Lifecycle, DataStore/EncryptedSharedPreferences), Retrofit + OkHttp, Firebase Cloud Messaging, Android `MediaRecorder`, JUnit + Robolectric + MockWebServer for tests.

**Spec:** [docs/specs/2026-12-11-remote-audio-recording-design.md](../../specs/2026-12-11-remote-audio-recording-design.md)

## Global Constraints

- Kotlin + Jetpack components (design §7).
- The recording notification and system privacy indicator are never suppressed, delayed, or hidden — this is non-negotiable and platform-enforced (design §4).
- Max recording duration: 7200 seconds (2 hours) — auto-stop with `stop_reason = "duration limit reached"` if no `STOP_RECORDING` arrives first (confirmed with user; design §8).
- Commands must be deduplicated by command ID — a redelivered FCM push must not double-execute (design §6).
- `RECORD_AUDIO` permission and "allow remote recording" are granted once; after that, commands apply without a new prompt (design §5, Approach B).
- FCM is the command delivery/wake mechanism (design §7).
- `common` module's `ApiService` interface (defined in Task 1 below) is shared verbatim with the controller app plan — do not rename or re-shape it there.

## Review Focus

- A duplicate/redelivered FCM push for the same command must not start or stop recording twice. (Task 4)
- A recording left running with no `STOP_RECORDING` must auto-stop at the 2-hour cap, not run indefinitely draining battery/storage. (Task 5)
- An upload interrupted by a network drop must retry with backoff, not silently discard the recorded file. (Task 6)
- `RECORD_AUDIO` permission revoked between pairing and a later command must make the next `START_RECORDING` fail fast and explicitly (`FAILED` + reason), not crash the service or leave the command hanging. (Task 5)
- The app's "remote control enabled" state shown in the UI must reflect whether the foreground service is actually still running — not a cached preference — so a process kill by the OS is visible to the user as "disabled," never falsely shown as still on. (Task 3)
- `MediaRecorder.start()` failing (e.g. insufficient storage) must be caught and reported to the backend as `FAILED` with a reason, never crash the app or hang the command. (Task 5)

---

### Task 1: Common module — network client & models

**Files:**
- Create: `android-app/common/build.gradle.kts`
- Create: `android-app/common/src/main/java/tech/tequity/record/common/network/ApiModels.kt`
- Create: `android-app/common/src/main/java/tech/tequity/record/common/network/ApiService.kt`
- Create: `android-app/common/src/main/java/tech/tequity/record/common/network/ApiClient.kt`
- Create: `android-app/common/src/main/java/tech/tequity/record/common/auth/TokenStore.kt`
- Test: `android-app/common/src/test/java/tech/tequity/record/common/network/ApiClientTest.kt`

**Interfaces:**
- Produces (exact names other tasks and the controller app plan depend on):

```kotlin
// ApiModels.kt
data class DeviceRegistration(val deviceId: String, val deviceToken: String)
data class PairingCodeResponse(val pairingCode: String, val expiresAt: String)
data class PairingInfo(val pairingId: String, val status: String, val counterpartDeviceId: String?)
data class CommandDto(val id: String, val type: String, val state: String, val expiresAt: String, val failureReason: String?)
data class RecordingDto(val id: String, val status: String, val durationSeconds: Int?, val stopReason: String?, val createdAt: String)
data class RegisterRequest(val role: String)
data class HeartbeatRequest(val remoteControlEnabled: Boolean)
data class FcmTokenRequest(val fcmToken: String)
data class ClaimPairingRequest(val pairingCode: String)
data class CommandUpdateRequest(val state: String, val failureReason: String? = null)
data class CreateCommandRequest(val type: String)

// ApiService.kt
interface ApiService {
    @POST("/api/devices/register") suspend fun registerDevice(@Body body: RegisterRequest): DeviceRegistration
    @POST("/api/devices/heartbeat") suspend fun heartbeat(@Body body: HeartbeatRequest): Response<Unit>
    @POST("/api/devices/fcm-token") suspend fun updateFcmToken(@Body body: FcmTokenRequest): Response<Unit>
    @POST("/api/pairings/start") suspend fun startPairing(): PairingCodeResponse
    @POST("/api/pairings/claim") suspend fun claimPairing(@Body body: ClaimPairingRequest): PairingInfo
    @GET("/api/pairings/me") suspend fun getMyPairing(): PairingInfo
    @POST("/api/commands") suspend fun createCommand(@Body body: CreateCommandRequest): CommandDto
    @PATCH("/api/commands/{id}") suspend fun updateCommand(@Path("id") id: String, @Body body: CommandUpdateRequest): CommandDto
    @GET("/api/commands/{id}") suspend fun getCommand(@Path("id") id: String): CommandDto
    @Multipart @POST("/api/recordings") suspend fun uploadRecording(
        @Part file: MultipartBody.Part,
        @Part("startCommandId") startCommandId: RequestBody,
        @Part("stopCommandId") stopCommandId: RequestBody?,
        @Part("durationSeconds") durationSeconds: RequestBody,
        @Part("stopReason") stopReason: RequestBody
    ): RecordingDto
    @GET("/api/recordings") suspend fun listRecordings(): List<RecordingDto>
    @Streaming @GET("/api/recordings/{id}/file") suspend fun downloadRecording(@Path("id") id: String): Response<ResponseBody>
}

// TokenStore.kt
object TokenStore {
    fun save(context: Context, token: String)
    fun get(context: Context): String?
    fun clear(context: Context)
}

// ApiClient.kt
object ApiClient {
    fun create(baseUrl: String, tokenProvider: () -> String?): ApiService
}
```

- [ ] **Step 1: Write the failing test in `ApiClientTest.kt`**

```kotlin
@Test
fun `interceptor adds Authorization header when a token is stored`() {
    val server = MockWebServer()
    server.enqueue(MockResponse().setResponseCode(200).setBody("""{"deviceId":"x","deviceToken":"y"}"""))
    val api = ApiClient.create(server.url("/").toString()) { "test-token" }
    runBlocking { api.registerDevice(RegisterRequest("recorder")) }
    val recorded = server.takeRequest()
    assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
}

@Test
fun `interceptor omits Authorization header when no token is stored`() {
    val server = MockWebServer()
    server.enqueue(MockResponse().setResponseCode(200).setBody("""{"deviceId":"x","deviceToken":"y"}"""))
    val api = ApiClient.create(server.url("/").toString()) { null }
    runBlocking { api.registerDevice(RegisterRequest("recorder")) }
    val recorded = server.takeRequest()
    assertNull(recorded.getHeader("Authorization"))
}
```

- [ ] **Step 2: Run tests, verify they fail**

Run: `./gradlew :common:testDebugUnitTest --tests "*ApiClientTest*"`
Expected: FAIL (classes don't exist)

- [ ] **Step 3: Implement `ApiModels.kt`, `ApiService.kt`, `ApiClient.kt`, `TokenStore.kt`**

`TokenStore` backs onto `EncryptedSharedPreferences`. `ApiClient.create` builds a Retrofit instance over an `OkHttpClient` with an interceptor that adds `Authorization: Bearer <token>` only when `tokenProvider()` is non-null.

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Commit**

```bash
git add android-app/common
git commit -m "feat(common): add API client, models, and token store"
```

---

### Task 2: Registration & pairing flow (recorder)

**Files:**
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/MainActivity.kt`
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/pairing/PairingViewModel.kt`
- Test: `android-app/recorder/src/test/java/tech/tequity/record/recorder/pairing/PairingViewModelTest.kt`

**Interfaces:**
- Consumes: `ApiService` (Task 1): `registerDevice`, `startPairing`, `getMyPairing`; `TokenStore`.
- Produces:

```kotlin
sealed class PairingUiState {
    object Unregistered : PairingUiState()
    object Registered : PairingUiState()
    data class AwaitingClaim(val code: String) : PairingUiState()
    data class Paired(val controllerDeviceId: String) : PairingUiState()
    data class Error(val message: String) : PairingUiState()
}

class PairingViewModel(private val api: ApiService, private val tokenStore: TokenStoreApi) {
    val state: StateFlow<PairingUiState>
    fun register()
    fun startPairing()
    fun refreshPairingStatus()
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test
fun `register success transitions Unregistered to Registered and stores token`() = runTest {
    val fakeApi = FakeApiService(registerResult = DeviceRegistration("dev-1", "tok-1"))
    val vm = PairingViewModel(fakeApi, fakeTokenStore)
    vm.register()
    assertEquals(PairingUiState.Registered, vm.state.value)
    assertEquals("tok-1", fakeTokenStore.get())
}

@Test
fun `startPairing success transitions Registered to AwaitingClaim with the returned code`() = runTest {
    val fakeApi = FakeApiService(startPairingResult = PairingCodeResponse("123456", "2026-12-11T00:10:00Z"))
    val vm = PairingViewModel(fakeApi, fakeTokenStore).apply { register(); startPairing() }
    assertEquals(PairingUiState.AwaitingClaim("123456"), vm.state.value)
}

@Test
fun `refreshPairingStatus transitions AwaitingClaim to Paired once backend reports active`() = runTest {
    val fakeApi = FakeApiService(myPairingResult = PairingInfo("p-1", "active", "controller-1"))
    val vm = PairingViewModel(fakeApi, fakeTokenStore)
    vm.refreshPairingStatus()
    assertEquals(PairingUiState.Paired("controller-1"), vm.state.value)
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `PairingViewModel`**

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Implement `MainActivity.kt`** (collects `state` and renders the four states: register button, pairing code display, paired confirmation, error message)

- [ ] **Step 6: Commit**

```bash
git add android-app/recorder/src/main/java/.../MainActivity.kt android-app/recorder/src/main/java/.../pairing android-app/recorder/src/test/java/.../pairing
git commit -m "feat(recorder): add registration and pairing flow"
```

---

### Task 3: Foreground "remote control enabled" service

**Files:**
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/service/RemoteControlForegroundService.kt`
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/service/HeartbeatScheduler.kt`
- Modify: `android-app/recorder/src/main/java/.../MainActivity.kt` (add RECORD_AUDIO permission request + enable/disable toggle)
- Test: `android-app/recorder/src/test/java/tech/tequity/record/recorder/service/HeartbeatSchedulerTest.kt`
- Test: `android-app/recorder/src/test/java/tech/tequity/record/recorder/service/NotificationBuilderTest.kt` (Robolectric)

**Interfaces:**
- Consumes: `ApiService.heartbeat` (Task 1).
- Produces:

```kotlin
class HeartbeatScheduler(private val intervalMs: Long = 30_000, private val clock: () -> Long = System::currentTimeMillis) {
    fun start(onTick: suspend () -> Unit)
    fun stop()
}

fun buildRemoteControlNotification(context: Context): Notification
// CHANNEL_ID = "remote_control", ongoing = true, NOTIFICATION_ID = 1001

class RemoteControlForegroundService : Service() {
    companion object {
        fun isRunning(context: Context): Boolean // reads actual service state, not a cached preference
        fun start(context: Context)
        fun stop(context: Context)
    }
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test
fun `scheduler invokes callback at least twice over 70 seconds of virtual time`() = runTest {
    var count = 0
    val scheduler = HeartbeatScheduler(intervalMs = 30_000, clock = { testScheduler.currentTime })
    scheduler.start { count++ }
    advanceTimeBy(70_000)
    assertTrue(count >= 2)
    scheduler.stop()
}

@Test
fun `scheduler stop halts further ticks`() = runTest {
    var count = 0
    val scheduler = HeartbeatScheduler(intervalMs = 10_000, clock = { testScheduler.currentTime })
    scheduler.start { count++ }
    advanceTimeBy(15_000)
    scheduler.stop()
    val countAfterStop = count
    advanceTimeBy(50_000)
    assertEquals(countAfterStop, count)
}

@Test
fun `remote control notification is ongoing on the correct channel`() {
    val notification = buildRemoteControlNotification(context)
    assertEquals("remote_control", notification.channelId)
    assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `HeartbeatScheduler`, `buildRemoteControlNotification`, `RemoteControlForegroundService`**

`RemoteControlForegroundService.isRunning()` checks the actual process-level running flag (e.g. a static `AtomicBoolean` set in `onCreate`/cleared in `onDestroy`), not a `SharedPreferences` toggle — this is what makes the UI correctly show "disabled" after an OS kill rather than a stale "enabled."

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Wire `MainActivity.kt`:** request `RECORD_AUDIO` via `ActivityResultContracts.RequestPermission`; on grant, show the enable/disable toggle; toggle reads `RemoteControlForegroundService.isRunning()` on every resume (not a cached value) to reflect true state.

- [ ] **Step 6: Commit**

```bash
git add android-app/recorder/src/main/java/.../service android-app/recorder/src/main/java/.../MainActivity.kt android-app/recorder/src/test/java/.../service
git commit -m "feat(recorder): add remote-control foreground service and heartbeat"
```

---

### Task 4: FCM receiver & command deduplication

**Files:**
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/fcm/RecorderFcmService.kt`
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/command/CommandDeduplicator.kt`
- Test: `android-app/recorder/src/test/java/tech/tequity/record/recorder/command/CommandDeduplicatorTest.kt`

**Interfaces:**
- Produces:

```kotlin
class CommandDeduplicator(private val maxSeen: Int = 50) {
    fun isDuplicate(commandId: String): Boolean // false first time for an id, true thereafter; bounded memory
}

class RecorderFcmService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) // parses {commandId, type} from message.data, checks deduplicator, dispatches to CommandExecutor.execute if not a duplicate
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test
fun `isDuplicate is false the first time and true on repeat`() {
    val dedup = CommandDeduplicator()
    assertFalse(dedup.isDuplicate("cmd-1"))
    assertTrue(dedup.isDuplicate("cmd-1"))
}

@Test
fun `isDuplicate evicts the oldest id once maxSeen distinct ids have been seen`() {
    val dedup = CommandDeduplicator(maxSeen = 3)
    dedup.isDuplicate("cmd-1")
    dedup.isDuplicate("cmd-2")
    dedup.isDuplicate("cmd-3")
    dedup.isDuplicate("cmd-4") // evicts cmd-1
    assertFalse(dedup.isDuplicate("cmd-1")) // treated as new again
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `CommandDeduplicator`** (bounded `LinkedHashSet` or similar with eviction) and `RecorderFcmService`

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Commit**

```bash
git add android-app/recorder/src/main/java/.../fcm android-app/recorder/src/main/java/.../command/CommandDeduplicator.kt android-app/recorder/src/test/java/.../command/CommandDeduplicatorTest.kt
git commit -m "feat(recorder): receive FCM commands with deduplication"
```

---

### Task 5: Recording lifecycle (start/stop/auto-stop)

**Files:**
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/recording/RecordingManager.kt`
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/command/CommandExecutor.kt`
- Test: `android-app/recorder/src/test/java/tech/tequity/record/recorder/recording/RecordingManagerTest.kt`
- Test: `android-app/recorder/src/test/java/tech/tequity/record/recorder/command/CommandExecutorTest.kt`

**Interfaces:**
- Consumes: `ApiService.updateCommand` (Task 1), `CommandDto`.
- Produces:

```kotlin
const val MAX_RECORDING_DURATION_MS = 7_200_000L // 2 hours

data class RecordingResult(val file: File, val durationMs: Long, val stopReason: String)

class RecordingManager(
    private val recorderFactory: () -> MediaRecorder,
    private val clock: () -> Long,
    private val onAutoStop: (RecordingResult) -> Unit
) {
    fun start(outputFile: File) // throws IOException on failure (e.g. insufficient storage)
    fun stop(reason: String): RecordingResult
    val isRecording: Boolean
}

class CommandExecutor(
    private val api: ApiService,
    private val recordingManager: RecordingManager,
    private val uploader: RecordingUploader
) {
    suspend fun execute(commandId: String, type: String)
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test
fun `recording auto-stops after the duration cap with reason duration limit reached`() {
    val fakeClock = FakeClock(start = 0L)
    var autoStopResult: RecordingResult? = null
    val manager = RecordingManager({ fakeMediaRecorder }, fakeClock::now) { autoStopResult = it }
    manager.start(tempFile())
    fakeClock.advanceBy(MAX_RECORDING_DURATION_MS + 1_000)
    manager.checkAutoStop() // or an internal timer firing in a real impl; test drives it explicitly
    assertEquals("duration limit reached", autoStopResult?.stopReason)
}

@Test
fun `manual stop before the cap reports reason command`() {
    val manager = RecordingManager({ fakeMediaRecorder }, { 0L }) {}
    manager.start(tempFile())
    val result = manager.stop("command")
    assertEquals("command", result.stopReason)
}

@Test
fun `executor reports FAILED with a storage-related reason when start throws`() = runTest {
    val fakeApi = FakeApiService()
    val failingManager = RecordingManager({ throw IOException("No space left on device") }, { 0L }) {}
    val executor = CommandExecutor(fakeApi, failingManager, FakeUploader())
    executor.execute("cmd-1", "START_RECORDING")
    assertEquals("FAILED", fakeApi.lastUpdateCommandRequest?.state)
    assertTrue(fakeApi.lastUpdateCommandRequest?.failureReason?.contains("space") == true)
}

@Test
fun `executor reports FAILED with a permission-related reason when RECORD_AUDIO was revoked`() = runTest {
    val fakeApi = FakeApiService()
    val permissionDeniedManager = RecordingManager({ throw SecurityException("RECORD_AUDIO permission denied") }, { 0L }) {}
    val executor = CommandExecutor(fakeApi, permissionDeniedManager, FakeUploader())
    executor.execute("cmd-3", "START_RECORDING")
    assertEquals("FAILED", fakeApi.lastUpdateCommandRequest?.state)
    assertTrue(fakeApi.lastUpdateCommandRequest?.failureReason?.contains("permission", ignoreCase = true) == true)
}

@Test
fun `executor reports FAILED for an unknown command type`() = runTest {
    val fakeApi = FakeApiService()
    val executor = CommandExecutor(fakeApi, fakeRecordingManager, FakeUploader())
    executor.execute("cmd-2", "BOGUS_TYPE")
    assertEquals("FAILED", fakeApi.lastUpdateCommandRequest?.state)
    assertTrue(fakeApi.lastUpdateCommandRequest?.failureReason?.contains("unknown command type", ignoreCase = true) == true)
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `RecordingManager` and `CommandExecutor`**

On `START_RECORDING`: patch `ACKNOWLEDGED`, call `recordingManager.start`, patch `EXECUTED` on success or `FAILED` (catching both `IOException` — storage — and `SecurityException` — revoked permission — with a reason describing which) on failure. On `STOP_RECORDING`: patch `ACKNOWLEDGED`, call `recordingManager.stop("command")`, hand the result to the uploader, patch `EXECUTED`.

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Commit**

```bash
git add android-app/recorder/src/main/java/.../recording android-app/recorder/src/main/java/.../command/CommandExecutor.kt android-app/recorder/src/test/java/.../recording android-app/recorder/src/test/java/.../command/CommandExecutorTest.kt
git commit -m "feat(recorder): add recording lifecycle with 2-hour auto-stop"
```

---

### Task 6: Recording upload with retry

**Files:**
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/upload/RecordingUploader.kt`
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/upload/BackoffPolicy.kt`
- Test: `android-app/recorder/src/test/java/tech/tequity/record/recorder/upload/RecordingUploaderTest.kt`

**Interfaces:**
- Consumes: `ApiService.uploadRecording` (Task 1).
- Produces:

```kotlin
data class BackoffPolicy(val maxRetries: Int = 5, val initialDelayMs: Long = 2_000)

class RecordingUploader(private val api: ApiService, private val backoff: BackoffPolicy = BackoffPolicy()) {
    suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?): Boolean
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test
fun `upload succeeds on the first try`() = runTest {
    val fakeApi = FakeApiService(uploadResult = RecordingDto("r-1", "completed", 12, "command", "2026-12-11T00:00:00Z"))
    val uploader = RecordingUploader(fakeApi)
    val success = uploader.upload(fakeRecordingResult(), "cmd-1", "cmd-2")
    assertTrue(success)
    assertEquals(1, fakeApi.uploadCallCount)
}

@Test
fun `upload retries once after a network failure then succeeds`() = runTest {
    val fakeApi = FakeApiService(failFirstNCalls = 1, uploadResult = RecordingDto("r-1", "completed", 12, "command", "2026-12-11T00:00:00Z"))
    val uploader = RecordingUploader(fakeApi, BackoffPolicy(maxRetries = 5, initialDelayMs = 1))
    val success = uploader.upload(fakeRecordingResult(), "cmd-1", "cmd-2")
    assertTrue(success)
    assertEquals(2, fakeApi.uploadCallCount)
}

@Test
fun `upload gives up after maxRetries exhausted`() = runTest {
    val fakeApi = FakeApiService(failFirstNCalls = 10)
    val uploader = RecordingUploader(fakeApi, BackoffPolicy(maxRetries = 3, initialDelayMs = 1))
    val success = uploader.upload(fakeRecordingResult(), "cmd-1", "cmd-2")
    assertFalse(success)
    assertEquals(3, fakeApi.uploadCallCount)
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `BackoffPolicy` and `RecordingUploader`**

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Commit**

```bash
git add android-app/recorder/src/main/java/.../upload android-app/recorder/src/test/java/.../upload
git commit -m "feat(recorder): add recording upload with retry backoff"
```

---

### Task 7: Permission & battery-optimization onboarding

**Files:**
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/onboarding/BatteryOptimizationHelper.kt`
- Create: `android-app/recorder/src/main/java/tech/tequity/record/recorder/onboarding/OnboardingActivity.kt`
- Create: `docs/oem-battery-settings.md`
- Test: `android-app/recorder/src/test/java/tech/tequity/record/recorder/onboarding/BatteryOptimizationHelperTest.kt` (Robolectric)

**Interfaces:**
- Produces:

```kotlin
object BatteryOptimizationHelper {
    fun isIgnoringBatteryOptimizations(context: Context): Boolean
    fun requestIgnoreBatteryOptimizations(activity: Activity) // launches REQUEST_IGNORE_BATTERY_OPTIMIZATIONS intent
}
```

- [ ] **Step 1: Write the failing test**

```kotlin
@Test
fun `isIgnoringBatteryOptimizations reflects what PowerManager reports`() {
    shadowOf(powerManager).setIgnoringBatteryOptimizations(packageName, true)
    assertTrue(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context))
}
```

- [ ] **Step 2: Run test, verify it fails**

- [ ] **Step 3: Implement `BatteryOptimizationHelper` and `OnboardingActivity`** (walks through permission grant → enable remote control → battery optimization exemption, in that order)

- [ ] **Step 4: Run test, verify it passes**

- [ ] **Step 5: Write `docs/oem-battery-settings.md`** covering Xiaomi (MIUI), Oppo, Vivo, Samsung manual steps, and a note that this guide is written from documentation and should be verified against a physical device of each brand when one becomes available (per design doc §4 OEM limitation).

- [ ] **Step 6: Commit**

```bash
git add android-app/recorder/src/main/java/.../onboarding docs/oem-battery-settings.md
git commit -m "feat(recorder): add onboarding and OEM battery-optimization guidance"
```

---

### Task 8: App wiring & manifest

**Files:**
- Modify: `android-app/recorder/src/main/AndroidManifest.xml`
- Modify: `android-app/recorder/build.gradle.kts`
- Modify: `android-app/gradle/libs.versions.toml`

**Interfaces:** none new — wiring only.

- [ ] **Step 1: Add manifest entries**

Permissions: `RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`, `INTERNET`. Register `RecorderFcmService` (intent-filter `com.google.firebase.MESSAGING_EVENT`) and `RemoteControlForegroundService` (`android:foregroundServiceType="microphone"`).

- [ ] **Step 2: Add dependencies to `build.gradle.kts`**

Retrofit, OkHttp (+ MockWebServer for tests), Firebase Messaging, AndroidX Lifecycle/ViewModel, EncryptedSharedPreferences (`androidx.security:security-crypto`), Robolectric (test). Pin exact versions in `libs.versions.toml`, shared with the `controller` and `common` modules.

- [ ] **Step 3: Build the debug APK**

Run: `./gradlew :recorder:assembleDebug`
Expected: `BUILD SUCCESSFUL`

- [ ] **Step 4: Run the full recorder test suite**

Run: `./gradlew :recorder:testDebugUnitTest :common:testDebugUnitTest`
Expected: all tests from Tasks 1–7 PASS

- [ ] **Step 5: Commit**

```bash
git add android-app/recorder/src/main/AndroidManifest.xml android-app/recorder/build.gradle.kts android-app/gradle/libs.versions.toml
git commit -m "feat(recorder): wire manifest and dependencies, verify debug build"
```
