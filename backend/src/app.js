const express = require('express');
const devicesRouter = require('./routes/devices');
const pairingsRouter = require('./routes/pairings');
const commandsRouter = require('./routes/commands');
const recordingsRouter = require('./routes/recordings');

const app = express();

app.use(express.json());

app.get('/health', (req, res) => {
  res.status(200).json({ status: 'ok' });
});

app.use('/api/devices', devicesRouter);
app.use('/api/pairings', pairingsRouter);
app.use('/api/commands', commandsRouter);
app.use('/api/recordings', recordingsRouter);

module.exports = app;
