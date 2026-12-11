const express = require('express');
const devicesRouter = require('./routes/devices');
const pairingsRouter = require('./routes/pairings');
const commandsRouter = require('./routes/commands');

const app = express();

app.use(express.json());

app.use('/api/devices', devicesRouter);
app.use('/api/pairings', pairingsRouter);
app.use('/api/commands', commandsRouter);

module.exports = app;
