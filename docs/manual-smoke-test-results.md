# Manual smoke test results — Controller app (Task 5)

Date: 2026-12-12
Environment: Android Studio emulator `Pixel_6` (`emulator-5554`), backend running locally against a
disposable local Postgres instance (not the production database).

## Setup

- Built both debug APKs: `android-app/controller/build/outputs/apk/debug/controller-debug.apk` and
  `android-app/recorder/build/outputs/apk/debug/recorder-debug.apk`.
- Started a throwaway local Postgres 18 instance (`initdb` + `pg_ctl`, trust auth, port 55432,
  data dir under the session scratch directory — discarded after the test) and loaded
  `backend/src/db/schema.sql` into a fresh `record` database.
- Ran the backend locally with `DATABASE_URL=postgres://postgres@localhost:55432/record PORT=3000
  node src/server.js` (`FIREBASE_SERVICE_ACCOUNT_PATH` left unset — firebase-admin initializes
  lazily and is not required for the non-FCM parts of this test).
- Installed both APKs on the emulator with `adb install -r`.
- The controller debug build points at `http://10.0.2.2:3000` (the emulator's host-loopback
  alias), matching the backend's default port, so no code changes were needed to reach it.

## What was tested and worked

1. **Recorder onboarding and registration**: launched the recorder app, granted microphone and
   notification permissions, registered the device (`POST /api/devices/register` succeeded),
   generated a pairing code via "Start pairing".
2. **Controller registration**: launched the controller app, saw the Task 1
   `ControllerPairingScreen` in its `Unregistered` state ("This device is not registered yet."),
   tapped "Register device" — the app registered successfully and moved to the pairing-code entry
   state.
3. **Pairing claim**: entered the recorder's pairing code on the controller and tapped "Pair".
   `POST /api/pairings/claim` succeeded and the pairing became `active` in the database.
4. **NavHost navigation — this task's core deliverable**: once `ControllerPairingUiState.Paired`
   was reached, the app automatically navigated from the `"pairing"` route to the `"status"` route
   (no manual action needed), matching the brief's requirement ("navigates `pairing → status` once
   `ControllerPairingUiState.Paired` is reached"). The status screen rendered "Recorder: offline"
   (live `DeviceStatusViewModel` state from the WebSocket) and Start/Stop recording buttons.
5. **Command send pipeline**: tapped "Start recording" on the controller's status screen. This
   called `CommandSender.sendStart()` → `POST /api/commands`, and the live WebSocket pushed a
   `command.updated` event back to the UI, which updated to show "Last command state: FAILED" —
   expected, since the paired recorder device was never actually connected to receive the command
   over FCM (see Limitations below). This exercises the full command-send and live-status-update
   code path (`CommandSender`, `StatusSocketClient`, `DeviceStatusViewModel`) end-to-end against a
   real backend, short of the recorder actually executing the command.
6. **History navigation**: tapped "View recording history" on the status screen — the app
   navigated to the `"history"` route and `RecordingHistoryScreen` correctly called `refresh()` on
   load, showing "No recordings yet" (an empty list, since no recording had completed).
7. **History screen with real data**: inserted a fake `completed` row directly into the local test
   database's `recordings` table for the active pairing (duration 125s, stop reason
   `STOP_COMMAND`). Re-opened the history screen (back to status, then "View recording history"
   again) — it correctly fetched and rendered the row: status `completed`, duration `2:05`, stop
   reason `STOP_COMMAND`.
8. **Back navigation**: pressing the system back button from the history screen returned to the
   status screen; its `DeviceStatusViewModel` (and WebSocket connection) is recreated fresh on
   re-entry, since Compose Navigation disposes a destination's composition when it's no longer the
   current entry. This is expected behavior (not a bug): the back-stack entry's route is preserved,
   but the screen's local objects created with `remember` are not retained across navigating away
   and back, so the client reconnects to the status WebSocket each time status becomes visible
   again.

## A pre-existing backend bug discovered (not part of this task's scope)

While running the pairing-claim flow, the controller first showed: "Error: Pairing succeeded but
no recorder device was returned." Investigation showed `POST /api/pairings/claim`
(`backend/src/routes/pairings.js`) returns the field `recorderDeviceId`, but the Android
`PairingInfo` DTO (`android-app/common/.../ApiModels.kt`) — and the sibling `GET
/api/pairings/me` endpoint, which returns the field correctly — both expect `counterpartDeviceId`.
This means **every real claim call against the unpatched backend fails to surface the recorder's
device ID to the controller UI**, even though the pairing itself is created successfully
server-side. `ControllerPairingViewModelTest` doesn't catch this because its fake `ApiService`
returns a `PairingInfo` object directly (bypassing JSON field-name mapping entirely).

To finish verifying the NavHost's `Paired`-triggered navigation against a real backend, I
temporarily patched `backend/src/routes/pairings.js` locally (renaming `recorderDeviceId` →
`counterpartDeviceId` in the `/claim` response) and restarted the backend. This was **not
committed** — `backend/src/routes/pairings.js` is back to its original content (confirmed with
`git diff`), and the local Postgres/backend processes used for this test were temporary and have
been stopped. **This is a real bug in merged backend code and should be fixed in a follow-up** (one
line: change `recorderDeviceId:` to `counterpartDeviceId:` in the `/claim` handler); it's outside
this task's file scope (`android-app/controller/**`) so it was not fixed here.

## What could NOT be tested, and why

- **Actual command delivery to the recorder (`START_RECORDING`/`STOP_RECORDING` round-trip)**: the
  repo ships a placeholder `google-services.json`, not real Firebase credentials, so
  `firebase-admin` cannot deliver FCM pushes to the recorder device. Sending a command from the
  controller reaches the backend and is persisted (`PENDING` → eventually `FAILED` once the
  recorder doesn't acknowledge it), and the controller's WebSocket correctly reflects that
  terminal state live, but the recorder app never receives the push, never starts `MediaRecorder`,
  and never shows its remote-control notification. This is an environment limitation (no real
  Firebase project), not a defect in the Task 1–5 code; it can only be exercised once real Firebase
  credentials are supplied.
- Because the above round-trip can't run, a recording the recorder app itself uploads was never
  available for the history screen; the history screen's "renders real data" path was instead
  verified using a fake row inserted directly into the test database per the task's documented
  allowance ("you can insert a fake completed recording directly into the backend's test DB to
  populate this").

## Cleanup

- The local Postgres instance and backend `node` process used for this test were both stopped and
  their data discarded; nothing from this test environment is part of the committed changes.
- Both debug APKs remain installed on the emulator from this session; this is harmless and not
  part of the commit.
