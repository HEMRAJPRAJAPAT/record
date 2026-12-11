# Remote Audio Recording System — Design Document

Status: Draft, awaiting approval
Date: 2026-12-11

**Scope confirmed with you:** this is one controller phone and one
recorder phone (not a multi-tenant service for many pairs). Backend will
run on your local machine for development; production hosting is a
later decision. Recordings auto-stop after 2 hours if no `STOP_RECORDING`
arrives. Firebase project status is unconfirmed — treated as "assume not
yet set up" below, with creating/verifying one as an explicit early step.

## 1. Intent and Why

Two Android phones. One (the **controller**) sends commands to the other
(the **recorder**). The recorder captures audio on command and reports
its status back. This is a real, working system — not a UI mockup — with
a backend, a database, push-based command delivery, and a tested,
installable APK on both ends.

The recorder's owner must know, every time, that recording is happening.
Android enforces this at the OS level (a persistent notification + a
system-drawn green/orange privacy indicator whenever the mic is active),
and this design does not attempt to work around it. Consent is a
requirement here, not a constraint being tolerated.

## 2. Goals

- Controller phone can register a recorder device, see its connection
  and recording status, and send `START_RECORDING` / `STOP_RECORDING`.
- Recorder phone, after a one-time setup (permission grant + enabling
  "allow remote recording"), can receive and execute commands without
  being manually opened each time — within what Android's background
  execution model allows.
- Every command is authenticated, authorized, and tracked through
  explicit states (`PENDING → DELIVERED → ACKNOWLEDGED → EXECUTED /
  FAILED / EXPIRED`).
- Recordings are uploaded, stored, and retrievable with metadata
  (device, timestamp, duration, triggering command).
- The system degrades honestly under real conditions: no network, app
  killed by the OS, device offline, permission revoked, duplicate or
  delayed commands. The controller is only ever told a recording
  started/stopped once the recorder actually confirms it.

## 3. Non-Goals

- No covert or hidden recording. The mic notification and system privacy
  indicator are not, and will not be, suppressed, delayed past their
  OS-mandated appearance, or hidden by any means (see §4).
- No support for rooted devices, custom ROMs, or MDM/Device Owner mode
  in this version — out of scope unless later requested with a stated
  need.
- No polished visual design for the controller interface — functional
  and reliable, not pixel-perfect.
- No iOS support in this phase.

## 4. Platform Constraints (researched, not assumed)

- **Foreground service notification**: any app recording audio via
  `MediaRecorder`/`AudioRecord` from other than a direct, in-the-moment
  user tap must run a foreground service with `microphone` type
  (Android 10+), which **requires** a visible, non-dismissible-during-use
  notification. This is enforced by the OS; there is no manifest flag or
  API to suppress it.
- **Privacy indicator (Android 12+)**: a system-drawn green/orange dot in
  the status bar appears automatically whenever any app holds the mic.
  It is rendered by System UI, a part of the OS no app process can draw
  over, delay, or suppress.
- **Background mic start**: Android restricts starting a foreground
  service with microphone access from the background (app not visible,
  no recent user interaction) on Android 9+ (tightened further on 14).
  A push notification (FCM) **can** wake the app process and let it
  start the foreground service, but only while the user has previously
  granted "allow this app to run a microphone foreground service while
  in background" — practically, this means:
  - `RECORD_AUDIO` runtime permission, granted once.
  - The recorder app keeps a long-lived foreground service alive (with
    its own always-on notification, e.g. "Remote recording is
    enabled") while remote control is turned on. Commands then start/stop
    the actual recording *within* that already-running foreground
    context, which Android permits.
  - If the OS kills the process anyway (aggressive OEM battery
    managers, device reboot, user force-stop), the service — and the
    ability to receive remote commands — stops until the recorder's
    owner reopens the app and re-enables it.
- **Battery optimization / OEM restrictions**: Xiaomi (MIUI), Oppo,
  Vivo, and Samsung all have additional background-kill behavior beyond
  stock Android. The app will request exemption from standard Android
  battery optimization (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) and ship
  a per-OEM settings guide, but cannot force these manufacturers' custom
  task killers to back off — this is a documented limitation, not a bug
  to "fix" later.

## 5. Approaches Considered

**A. Ask for consent on every single recording** — each `START_RECORDING`
triggers a local prompt on the recorder ("Allow this recording?"); only
then does it start. Highest trust/consent clarity, but adds a human
approval step the controller can't bypass, and recording can't start
"immediately" as requested.

**B. One-time enablement, then remote control works directly** — the
recorder's owner grants mic permission and flips on "allow remote
recording" once; after that, the controller's `START_RECORDING` /
`STOP_RECORDING` take effect immediately, no new prompt per command. The
always-on notification/indicator rule still applies every time it
actually records. This matches what was asked for and is what Android's
model actually supports well — it's the standard pattern used by
legitimate screen recorders, dash-cam-style apps, and remote dictation
tools. **Selected.**

**C. MDM/Device Owner mode** — gives access to stronger system APIs, but
requires enterprise enrollment and is visibly disclosed to the user by
the OS as a managed device; out of scope per §3, revisit only if you
actually manage these devices via MDM.

Picked: **B**, per your explicit confirmation.

## 6. Architecture

```
┌─────────────────┐         HTTPS (REST)          ┌──────────────────┐
│  Controller App  │ ───────────────────────────▶ │                  │
│  (Kotlin/Android)│ ◀─────────────────────────── │   Backend API    │
│                  │         WSS (live status)     │  Node + Express  │
└─────────────────┘ ◀───────────────────────────▶ │  + WebSocket     │
                                                     │                  │
┌──────────────────┐        FCM (command push)     │                  │
│   Recorder App    │ ◀───────────────────────────│                  │
│  (Kotlin/Android)  │ ───────────────────────────▶│                  │
│  Foreground Svc +  │   HTTPS (ack, status,         └──────┬───────────┘
│  MediaRecorder     │    recording upload)                 │
└──────────────────┘                                        ▼
                                                     ┌──────────────────┐
                                                     │   PostgreSQL     │
                                                     │ + file storage   │
                                                     │ (local disk /S3) │
                                                     └──────────────────┘
```

- **Device registration**: each app instance registers with the backend
  on first run, gets a device ID + long-lived API credential (stored in
  Android Keystore, never hardcoded). Pairing controller ↔ recorder is
  done via a short pairing code shown on the recorder and entered on the
  controller. Scoped to one controller ↔ one recorder for this phase
  (confirmed above); no multi-device/account layer. Since the backend
  runs on your local network for now, registration is implicitly gated
  by "who can reach your local machine," not by a public internet-facing
  invite/account system — revisit if the backend ever moves to a public
  host.
- **Firebase/FCM setup**: required before Phase 4/5 (backend and Android
  push-delivery work) can be tested end-to-end. Will verify whether your
  existing Google/Firebase account already has a usable project, and if
  not, create one and wire up `google-services.json` (both app modules)
  + a service-account key (backend's Firebase Admin SDK) as an explicit
  early task — flagged as a blocking prerequisite, not an afterthought.
- **Recording duration cap**: auto-stop at 2 hours if no
  `STOP_RECORDING` arrives first, protecting against storage/battery
  drain from a lost stop command or a closed controller app. Reported to
  the controller as `EXECUTED` with a reason of "duration limit reached."
- **Command delivery**: controller calls `POST /commands` → backend
  persists it as `PENDING`, pushes via FCM data message to the recorder
  → recorder acks `DELIVERED` on receipt → executes → reports
  `ACKNOWLEDGED`/`EXECUTED`/`FAILED` → backend relays the update to the
  controller over WebSocket (falls back to poll if the socket is down).
- **Idempotency**: every command has a server-generated UUID; the
  recorder deduplicates by UUID so a redelivered push can't trigger a
  double start/stop. Commands carry an expiry (e.g. 2 minutes); if the
  recorder is offline past that, the backend marks it `EXPIRED` instead
  of silently queuing forever.
- **Recording upload**: recorder uploads the finished file over HTTPS
  (resumable in a later iteration; single-shot `multipart/form-data` for
  v1) with its metadata; backend stores the file and the metadata row,
  linked to the command that triggered it.
- **Auth model**: device credentials are bearer tokens scoped per
  device, issued at registration, rotated on demand; every command
  endpoint checks that the controller issuing it is paired with the
  target recorder device before accepting it.

## 7. Decided Technology

- **Android apps (both)**: Kotlin, Jetpack (ViewModel/Lifecycle/
  DataStore), standard Android Studio/Gradle project.
- **Recorder specifics**: `MediaRecorder` + foreground service
  (`FOREGROUND_SERVICE_TYPE_MICROPHONE`), FCM for wake/command delivery,
  OkHttp/Retrofit for backend calls.
- **Controller app**: native Kotlin screens (device list, pairing,
  status, history, start/stop) — no separate web dashboard in this
  phase; can be added later if wanted.
- **Backend**: Node.js + Express, WebSocket (`ws`) for live status push
  to the controller, Firebase Admin SDK to send FCM pushes to recorders.
- **Database**: PostgreSQL — command/device/status data is relational
  and needs strict state-transition consistency; chosen over MongoDB for
  that reason.
- **Audio file storage**: local disk in dev, swappable for S3-compatible
  storage in production via an interface — not stored in Postgres
  itself, only file path + metadata there.

## 8. Reliability Behaviors (explicit)

| Situation | Behavior |
|---|---|
| Recorder offline when command sent | Stays `PENDING`; marked `EXPIRED` after TTL; controller sees "device offline" |
| Duplicate command (push redelivered) | Deduplicated by command UUID on the recorder |
| Network drop mid-recording | Recording continues locally; upload retried with backoff once connectivity returns |
| App process killed by OS | Remote control stops working until the recorder's owner reopens the app and re-enables it; controller is told the device looks offline, never told a recording happened that didn't |
| Permission revoked mid-session | Next command fails fast with `FAILED` + reason, surfaced to controller |
| Insufficient storage on recorder | Recording fails explicitly, reported as `FAILED`, not silently truncated |
| Recording runs 2 hours with no `STOP_RECORDING` | Recorder auto-stops, uploads what was captured, reports `EXECUTED` with reason "duration limit reached" |

## 9. What's Left to the Builder

- Exact pairing-code UX details (length, expiry) — pick something
  reasonable (e.g. 6-digit, 10-minute expiry).
- Specific REST/WebSocket payload shapes — define in `api-specification.md`
  during Phase 2, following the states and entities above.
- Exact DB schema/migrations — define in `database-schema.md`.
- Choice of local dev file storage path vs. S3 — keep behind an
  interface so it's swappable without touching call sites.
- Test strategy specifics per phase 8 of the original brief (unit/API/
  Android/integration) — builder designs the actual test suites as
  implementation proceeds.
