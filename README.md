# record

## Backend setup

The backend is an Express + WebSocket server for pairing recorder/controller
devices, issuing and tracking remote recording commands, and storing uploaded
recordings. Source lives in `backend/`.

### Requirements

- Node.js (see `backend/package.json` for dependency versions)
- A Postgres database (see `backend/src/db/schema.sql` for the schema)

### Configuration

Copy `backend/.env.example` to `backend/.env` and fill in values:

- `DATABASE_URL` — Postgres connection string.
- `PORT` — port the HTTP/WebSocket server listens on (defaults to `3000`).
- `FIREBASE_SERVICE_ACCOUNT_PATH` — absolute path to a Firebase service
  account JSON key file, used to send FCM push notifications to recorder
  devices. Optional: firebase-admin initializes lazily on first real send, so
  the server (and the test suite, aside from `test/fcmService.test.js`'s own
  explicit credential tests) starts and runs fine with this unset until real
  Firebase project credentials are available.

`npm start` loads `backend/.env` automatically (via Node's `--env-file-if-exists`
flag; requires Node 20.6+), so `DATABASE_URL` and friends only need to be set
in that file, not re-exported in your shell.

### Database setup

Create the database named in `DATABASE_URL`, then apply the schema:

```bash
createdb record   # or whatever database name DATABASE_URL points at
psql -f backend/src/db/schema.sql "$DATABASE_URL"
```

Do this after creating `backend/.env` (so `DATABASE_URL` is defined) and
before `npm start`/`npm test` — the server does not apply the schema itself,
and connects to an empty database otherwise.

### Running

```bash
cd backend
npm install
npm start
```

This starts the HTTP server (with the `/ws` WebSocket endpoint attached),
`GET /health` for liveness checks, the command expiry sweep (every 15s), and
the recorder device status monitor (every 20s).

### Tests

```bash
cd backend
DATABASE_URL=postgres://user:password@localhost:5432/record_test npm test
```

Tests run against a real Postgres database — point `DATABASE_URL` at a
disposable test database before running `npm test`.
