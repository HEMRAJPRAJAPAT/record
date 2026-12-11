# Controller App Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the Kotlin Android app that runs on the controller phone: register and pair with the recorder, send `START_RECORDING`/`STOP_RECORDING`, show live device/recording status, and list recording history.

**Architecture:** Reuses the `common` module (network client, models) built in the recorder app plan. Adds a WebSocket client for live status with a polling fallback when the socket is disconnected, a thin command-sending wrapper, and Compose screens wired together with simple navigation.

**Tech Stack:** Kotlin, Jetpack Compose, Jetpack ViewModel/Lifecycle, the `common` module's Retrofit `ApiService`, OkHttp WebSocket, JUnit + MockWebServer/fake WebSocket server for tests.

**Spec:** [docs/specs/2026-12-11-remote-audio-recording-design.md](../../specs/2026-12-11-remote-audio-recording-design.md)

## Global Constraints

- Native Kotlin screens only — no separate web dashboard in this phase (design §7, confirmed).
- Uses the exact `ApiService` interface defined in the recorder app plan's Task 1 (`android-app/common`) — do not redefine or rename any of its methods or DTOs here.
- Live status arrives over WebSocket; when the socket is disconnected, the app falls back to polling rather than showing stale status indefinitely (design §6).
- Every command send and pairing action must surface a clear, specific error to the user on failure — never fail silently (original brief §6 "never report recording started/stopped unless confirmed").

## Review Focus

- Sending a command when there is no active pairing (backend 403) must show a clear error, not fail silently. (Task 3)
- An expired or wrong pairing code (backend 404/410) must produce a clear, specific error state. (Task 1)
- A pairing code for a recorder that's already paired with someone else (backend 409) must show a message that says so, not a generic failure. (Task 1)
- A WebSocket disconnect during an active session must trigger the polling fallback so status doesn't go stale — and stop polling again once the socket reconnects. (Task 3)
- A recording-history fetch that fails must leave the previously shown list intact rather than wiping it to empty. (Task 4)

---

### Task 1: Registration & pairing-code entry

**Files:**
- Create: `android-app/controller/src/main/java/tech/tequity/record/controller/MainActivity.kt`
- Create: `android-app/controller/src/main/java/tech/tequity/record/controller/pairing/ControllerPairingViewModel.kt`
- Test: `android-app/controller/src/test/java/tech/tequity/record/controller/pairing/ControllerPairingViewModelTest.kt`

**Interfaces:**
- Consumes (from `android-app/common`, as defined in the recorder app plan's Task 1): `ApiService.registerDevice`, `ApiService.claimPairing`, `TokenStore`.
- Produces:

```kotlin
sealed class ControllerPairingUiState {
    object Unregistered : ControllerPairingUiState()
    object Registered : ControllerPairingUiState()
    object Claiming : ControllerPairingUiState()
    data class Paired(val recorderDeviceId: String) : ControllerPairingUiState()
    data class Error(val message: String) : ControllerPairingUiState()
}

class ControllerPairingViewModel(private val api: ApiService, private val tokenStore: TokenStoreApi) {
    val state: StateFlow<ControllerPairingUiState>
    fun register()
    fun claim(code: String)
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test
fun `register stores token and transitions to Registered`() = runTest {
    val fakeApi = FakeApiService(registerResult = DeviceRegistration("dev-1", "tok-1"))
    val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore)
    vm.register()
    assertEquals(ControllerPairingUiState.Registered, vm.state.value)
}

@Test
fun `claim success transitions Registered to Paired with the recorder device id`() = runTest {
    val fakeApi = FakeApiService(claimResult = PairingInfo("p-1", "active", "recorder-1"))
    val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore).apply { register() }
    vm.claim("123456")
    assertEquals(ControllerPairingUiState.Paired("recorder-1"), vm.state.value)
}

@Test
fun `claim with a wrong or expired code shows a specific error`() = runTest {
    val fakeApi = FakeApiService(claimHttpError = 404)
    val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore).apply { register() }
    vm.claim("000000")
    val state = vm.state.value
    assertTrue(state is ControllerPairingUiState.Error)
    assertTrue((state as ControllerPairingUiState.Error).message.contains("invalid", ignoreCase = true))
}

@Test
fun `claim against an already-paired recorder shows a conflict-specific error`() = runTest {
    val fakeApi = FakeApiService(claimHttpError = 409)
    val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore).apply { register() }
    vm.claim("123456")
    val state = vm.state.value
    assertTrue(state is ControllerPairingUiState.Error)
    assertTrue((state as ControllerPairingUiState.Error).message.contains("already paired", ignoreCase = true))
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `ControllerPairingViewModel`**

Map HTTP 404 → "Invalid or expired pairing code", 410 → "Pairing code expired", 409 → "That recorder is already paired with another device".

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Implement `MainActivity.kt`** (register button, pairing-code text entry, paired confirmation, error display)

- [ ] **Step 6: Commit**

```bash
git add android-app/controller/src/main/java/.../MainActivity.kt android-app/controller/src/main/java/.../pairing android-app/controller/src/test/java/.../pairing
git commit -m "feat(controller): add registration and pairing-code entry"
```

---

### Task 2: Live status via WebSocket

**Files:**
- Create: `android-app/controller/src/main/java/tech/tequity/record/controller/ws/StatusSocketClient.kt`
- Test: `android-app/controller/src/test/java/tech/tequity/record/controller/ws/StatusSocketClientTest.kt`

**Interfaces:**
- Produces:

```kotlin
sealed class StatusEvent {
    data class CommandUpdated(val commandId: String, val state: String, val failureReason: String?) : StatusEvent()
    data class RecordingCreated(val recordingId: String, val status: String) : StatusEvent()
    data class DeviceStatus(val recorderOnline: Boolean) : StatusEvent()
}

class StatusSocketClient(private val baseWsUrl: String, private val tokenProvider: () -> String?) {
    fun connect(onEvent: (StatusEvent) -> Unit, onDisconnected: () -> Unit)
    fun disconnect()
}
```

- [ ] **Step 1: Write the failing tests** (using a local test WebSocket server, e.g. OkHttp `MockWebServer` with `enqueueWebSocketUpgrade`)

```kotlin
@Test
fun `connect delivers a parsed CommandUpdated event for a command_updated frame`() {
    val server = MockWebServer()
    val events = mutableListOf<StatusEvent>()
    // server pushes: {"type":"command.updated","commandId":"c-1","state":"EXECUTED","failureReason":null}
    val client = StatusSocketClient(server.url("/ws").toString()) { "tok" }
    client.connect(onEvent = { events.add(it) }, onDisconnected = {})
    // drive the server's enqueued frame, await delivery
    assertEquals(StatusEvent.CommandUpdated("c-1", "EXECUTED", null), events.first())
}

@Test
fun `connect delivers a parsed RecordingCreated event for a recording_created frame`() {
    // server pushes: {"type":"recording.created","recordingId":"r-1","status":"completed"}
    // assert events.first() == StatusEvent.RecordingCreated("r-1", "completed")
}

@Test
fun `a malformed frame is ignored, not crashing and not invoking onEvent`() {
    // server pushes: "not json"
    // assert events is empty and client is still connected
}

@Test
fun `onDisconnected fires when the server closes the connection`() {
    // server closes the socket; assert onDisconnected was invoked
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `StatusSocketClient`** over OkHttp `WebSocket`, parsing frames by `type` field, swallowing parse errors.

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Commit**

```bash
git add android-app/controller/src/main/java/.../ws android-app/controller/src/test/java/.../ws
git commit -m "feat(controller): add WebSocket client for live status"
```

---

### Task 3: Device status & command sending (with polling fallback)

**Files:**
- Create: `android-app/controller/src/main/java/tech/tequity/record/controller/commands/CommandSender.kt`
- Create: `android-app/controller/src/main/java/tech/tequity/record/controller/devicestatus/DeviceStatusViewModel.kt`
- Test: `android-app/controller/src/test/java/tech/tequity/record/controller/devicestatus/DeviceStatusViewModelTest.kt`

**Interfaces:**
- Consumes: `ApiService.createCommand`, `ApiService.getCommand` (`android-app/common`), `StatusSocketClient` (Task 2).
- Produces:

```kotlin
class CommandSender(private val api: ApiService) {
    suspend fun sendStart(): Result<CommandDto>
    suspend fun sendStop(): Result<CommandDto>
}

data class DeviceStatusUiState(val recorderOnline: Boolean, val lastCommandState: String?, val lastError: String?)

class DeviceStatusViewModel(
    private val socket: StatusSocketClient,
    private val sender: CommandSender,
    private val api: ApiService,
    private val pollIntervalMs: Long = 10_000
) {
    val uiState: StateFlow<DeviceStatusUiState>
    fun sendStart()
    fun sendStop()
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test
fun `sendStart success returns a PENDING command`() = runTest {
    val fakeApi = FakeApiService(createCommandResult = CommandDto("c-1", "START_RECORDING", "PENDING", "...", null))
    val sender = CommandSender(fakeApi)
    val result = sender.sendStart()
    assertTrue(result.isSuccess)
    assertEquals("PENDING", result.getOrNull()?.state)
}

@Test
fun `sendStart failure (no active pairing) returns a descriptive error`() = runTest {
    val fakeApi = FakeApiService(createCommandHttpError = 403)
    val sender = CommandSender(fakeApi)
    val result = sender.sendStart()
    assertTrue(result.isFailure)
}

@Test
fun `uiState lastCommandState updates when the socket delivers a CommandUpdated event`() = runTest {
    val fakeSocket = FakeStatusSocketClient()
    val vm = DeviceStatusViewModel(fakeSocket, CommandSender(FakeApiService()), FakeApiService())
    vm.sendStart()
    fakeSocket.emit(StatusEvent.CommandUpdated("c-1", "EXECUTED", null))
    assertEquals("EXECUTED", vm.uiState.value.lastCommandState)
}

@Test
fun `uiState recorderOnline updates when the socket delivers a DeviceStatus event`() = runTest {
    val fakeSocket = FakeStatusSocketClient()
    val vm = DeviceStatusViewModel(fakeSocket, CommandSender(FakeApiService()), FakeApiService())
    fakeSocket.emit(StatusEvent.DeviceStatus(recorderOnline = true))
    assertTrue(vm.uiState.value.recorderOnline)
}

@Test
fun `a socket disconnect starts polling getCommand, which stops once the socket reconnects`() = runTest {
    val fakeSocket = FakeStatusSocketClient()
    val fakeApi = FakeApiService(getCommandResult = CommandDto("c-1", "START_RECORDING", "EXECUTED", "...", null))
    val vm = DeviceStatusViewModel(fakeSocket, CommandSender(fakeApi), fakeApi, pollIntervalMs = 1_000)
    vm.sendStart()
    fakeSocket.triggerDisconnected()
    advanceTimeBy(2_500) // polling should have fired at least twice
    assertTrue(fakeApi.getCommandCallCount >= 2)
    fakeSocket.emit(StatusEvent.CommandUpdated("c-1", "EXECUTED", null)) // reconnect/event implies socket is back
    val countAfterReconnect = fakeApi.getCommandCallCount
    advanceTimeBy(5_000)
    assertEquals(countAfterReconnect, fakeApi.getCommandCallCount) // polling stopped
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `CommandSender` and `DeviceStatusViewModel`**

Map any non-2xx `createCommand`/`getCommand` failure to `Result.failure` with a message derived from the HTTP status. `DeviceStatusViewModel` starts a `pollIntervalMs` coroutine loop calling `api.getCommand` for the most recent command id on `onDisconnected`, cancels that loop the next time any `StatusEvent` arrives.

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Commit**

```bash
git add android-app/controller/src/main/java/.../commands android-app/controller/src/main/java/.../devicestatus android-app/controller/src/test/java/.../devicestatus
git commit -m "feat(controller): add command sending and live status with polling fallback"
```

---

### Task 4: Recording history screen

**Files:**
- Create: `android-app/controller/src/main/java/tech/tequity/record/controller/history/RecordingHistoryViewModel.kt`
- Create: `android-app/controller/src/main/java/tech/tequity/record/controller/history/RecordingHistoryScreen.kt`
- Test: `android-app/controller/src/test/java/tech/tequity/record/controller/history/RecordingHistoryViewModelTest.kt`

**Interfaces:**
- Consumes: `ApiService.listRecordings` (`android-app/common`).
- Produces:

```kotlin
data class RecordingHistoryUiState(val items: List<RecordingDto> = emptyList(), val error: String? = null)

class RecordingHistoryViewModel(private val api: ApiService) {
    val uiState: StateFlow<RecordingHistoryUiState>
    fun refresh()
}
```

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test
fun `refresh populates items from the API result`() = runTest {
    val fakeApi = FakeApiService(listRecordingsResult = listOf(RecordingDto("r-1", "completed", 12, "command", "2026-12-11T00:00:00Z")))
    val vm = RecordingHistoryViewModel(fakeApi)
    vm.refresh()
    assertEquals(1, vm.uiState.value.items.size)
}

@Test
fun `a failed refresh keeps the previous list and sets an error`() = runTest {
    val fakeApi = FakeApiService(listRecordingsResult = listOf(RecordingDto("r-1", "completed", 12, "command", "2026-12-11T00:00:00Z")))
    val vm = RecordingHistoryViewModel(fakeApi)
    vm.refresh()
    fakeApi.listRecordingsShouldFail = true
    vm.refresh()
    assertEquals(1, vm.uiState.value.items.size)
    assertNotNull(vm.uiState.value.error)
}
```

- [ ] **Step 2: Run tests, verify they fail**

- [ ] **Step 3: Implement `RecordingHistoryViewModel`** (keeps `items` from the last successful fetch on failure, sets `error` instead of clearing `items`)

- [ ] **Step 4: Run tests, verify they pass**

- [ ] **Step 5: Implement `RecordingHistoryScreen.kt`** (Compose list of recordings with status/duration/stop reason)

- [ ] **Step 6: Commit**

```bash
git add android-app/controller/src/main/java/.../history android-app/controller/src/test/java/.../history
git commit -m "feat(controller): add recording history screen"
```

---

### Task 5: Main UI composition, navigation, & build verification

**Files:**
- Create: `android-app/controller/src/main/java/tech/tequity/record/controller/MainActivity.kt` (modify from Task 1: add `NavHost`)
- Modify: `android-app/controller/build.gradle.kts`
- Modify: `android-app/controller/src/main/AndroidManifest.xml`

**Interfaces:** wires Tasks 1–4's screens together; no new business logic.

- [ ] **Step 1: Build a Compose `NavHost`** with routes `"pairing"`, `"status"`, `"history"`; navigates `pairing → status` once `ControllerPairingUiState.Paired` is reached; `status` screen has a button to `history`.

- [ ] **Step 2: Add manifest entries and dependencies**

Manifest: `INTERNET`. `build.gradle.kts`: Compose, OkHttp (WebSocket), Navigation-Compose. Use the same pinned versions from `android-app/gradle/libs.versions.toml` (established in the recorder app plan's Task 8).

- [ ] **Step 3: Build the debug APK**

Run: `./gradlew :controller:assembleDebug`
Expected: `BUILD SUCCESSFUL`

- [ ] **Step 4: Run the full controller test suite**

Run: `./gradlew :controller:testDebugUnitTest`
Expected: all tests from Tasks 1–4 PASS

- [ ] **Step 5: Manual smoke test**

Install both APKs on two devices/emulators; walk through: recorder registers and enables remote control → controller registers and claims the pairing code → controller sends `START_RECORDING` → recorder shows the notification/indicator and records → controller sends `STOP_RECORDING` → recording appears in the controller's history. Record the outcome in `docs/manual-smoke-test-results.md`.

- [ ] **Step 6: Commit**

```bash
git add android-app/controller/src/main/java/.../MainActivity.kt android-app/controller/build.gradle.kts android-app/controller/src/main/AndroidManifest.xml docs/manual-smoke-test-results.md
git commit -m "feat(controller): wire navigation, verify debug build and end-to-end smoke test"
```
