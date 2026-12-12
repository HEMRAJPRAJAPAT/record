const express = require('express');
const path = require('path');
const devicesRouter = require('./routes/devices');
const pairingsRouter = require('./routes/pairings');
const commandsRouter = require('./routes/commands');
const recordingsRouter = require('./routes/recordings');

const app = express();

app.use(express.json());

app.get('/health', (req, res) => {
  res.status(200).json({ status: 'ok' });
});

// Web control panel: a plain static HTML/JS page served at the site root.
// It talks to the API below via same-origin fetch/WebSocket calls (relative
// URLs), so no CORS configuration is needed.
app.use(express.static(path.join(__dirname, '..', 'public')));

app.use('/api/devices', devicesRouter);
app.use('/api/pairings', pairingsRouter);
app.use('/api/commands', commandsRouter);
app.use('/api/recordings', recordingsRouter);

// Final JSON error handler. Must be registered last, after every router,
// and must take exactly 4 params so Express recognizes it as an error
// handler rather than ordinary middleware. Without this, Express 5's
// default error handler returns an HTML body containing absolute server
// file paths from the stack trace for both malformed-JSON-body errors (400)
// and any 500 - this replaces that with a plain JSON body and never
// includes a stack trace.
//
// A malformed :id route param (not a valid UUID) surfaces here as a
// Postgres "invalid input syntax for type uuid" error (code 22P02). That is
// mapped to 400 "invalid id format" rather than 404: the request itself is
// malformed (not merely a well-formed id that happens not to exist), which
// 400 communicates more precisely, and is consistent with validateBody's
// existing 400-for-malformed-input convention elsewhere in this API.
// eslint-disable-next-line no-unused-vars
app.use((err, req, res, next) => {
  if (err && err.code === '22P02') {
    return res.status(400).json({ error: 'invalid id format' });
  }
  if (err instanceof SyntaxError && 'body' in err) {
    return res.status(400).json({ error: 'malformed request body' });
  }
  console.error(err);
  res.status(err && err.status ? err.status : 500).json({ error: 'internal server error' });
});

module.exports = app;
