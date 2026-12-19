// Web control panel — talks to this same backend via same-origin fetch/WebSocket.
// No build step: plain JS, loaded directly by index.html.

const STATE_RANK = {
  PENDING: 0,
  DELIVERED: 1,
  ACKNOWLEDGED: 2,
  EXECUTED: 3,
  FAILED: 3,
  EXPIRED: 3,
};

const el = (id) => document.getElementById(id);

const ui = {
  deviceBadge: el('deviceBadge'),
  pairingSection: el('pairingSection'),
  pairingUnregistered: el('pairingUnregistered'),
  pairingEnterCode: el('pairingEnterCode'),
  pairingPaired: el('pairingPaired'),
  pairingError: el('pairingError'),
  registerBtn: el('registerBtn'),
  codeInput: el('codeInput'),
  claimBtn: el('claimBtn'),
  recorderId: el('recorderId'),
  unpairBtn: el('unpairBtn'),
  statusSection: el('statusSection'),
  recorderOnline: el('recorderOnline'),
  lastCommandState: el('lastCommandState'),
  lastErrorRow: el('lastErrorRow'),
  lastError: el('lastError'),
  startBtn: el('startBtn'),
  stopBtn: el('stopBtn'),
  liveIndicator: el('liveIndicator'),
  historySection: el('historySection'),
  historyBody: el('historyBody'),
  historyEmpty: el('historyEmpty'),
  historyError: el('historyError'),
  refreshHistoryBtn: el('refreshHistoryBtn'),
};

// ---- Persisted state ----
function getToken() { return localStorage.getItem('deviceToken'); }
function setToken(t) { localStorage.setItem('deviceToken', t); }
function clearToken() { localStorage.removeItem('deviceToken'); localStorage.removeItem('deviceId'); }
function getDeviceId() { return localStorage.getItem('deviceId'); }
function setDeviceId(id) { localStorage.setItem('deviceId', id); }
function renderDeviceBadge() {
  const id = getDeviceId();
  if (id) {
    ui.deviceBadge.textContent = `Device: ${id.slice(0, 8)}…`;
    ui.deviceBadge.classList.remove('hidden');
  }
}
function getLastCommandId() { return localStorage.getItem('lastCommandId'); }
function setLastCommandId(id) {
  if (id) localStorage.setItem('lastCommandId', id);
  else localStorage.removeItem('lastCommandId');
}
function getLastCommandType() { return localStorage.getItem('lastCommandType'); }
function setLastCommandType(t) {
  if (t) localStorage.setItem('lastCommandType', t);
  else localStorage.removeItem('lastCommandType');
}

let lastCommandId = getLastCommandId();
let lastCommandType = getLastCommandType();
let lastCommandStateSeen = null; // highest-rank state we've shown, to never move backwards

// ---- Recording state machine ----
// Drives Start/Stop button enablement so a user can never send a command that
// the device is already guaranteed to reject (e.g. START while already
// recording, STOP while idle) just by clicking fast or clicking twice.
//   'unknown'  - haven't yet confirmed the real state (just booted/paired); both disabled.
//   'idle'     - nothing recording; only Start enabled.
//   'starting' - START sent, awaiting EXECUTED; both disabled.
//   'recording'- START EXECUTED; only Stop enabled.
//   'stopping' - STOP sent, awaiting EXECUTED; both disabled.
let recordingState = 'unknown';

function deriveRecordingState(type, state) {
  if (!type) return 'idle';
  if (type === 'START_RECORDING') {
    if (state === 'EXECUTED') return 'recording';
    if (state === 'FAILED' || state === 'EXPIRED') return 'idle';
    return 'starting'; // PENDING / DELIVERED / ACKNOWLEDGED
  }
  if (type === 'STOP_RECORDING') {
    if (state === 'EXECUTED') return 'idle';
    // Could not confirm the stop actually happened — safest assumption is the
    // recording is still going, so Stop stays available to retry rather than
    // silently letting the user think it's idle (and start a second one).
    if (state === 'FAILED' || state === 'EXPIRED') return 'recording';
    return 'stopping'; // PENDING / DELIVERED / ACKNOWLEDGED
  }
  return 'idle';
}

function renderRecordingButtons() {
  ui.startBtn.disabled = recordingState !== 'idle';
  ui.stopBtn.disabled = recordingState !== 'recording';
}
let pollTimer = null;
let ws = null;
let wsBackoffMs = 1000;
let wsConfirmed = false;
let wsStableTimer = null;
let authRejected = false;

function showError(target, message) {
  target.textContent = message;
  target.classList.remove('hidden');
}
function hideError(target) {
  target.classList.add('hidden');
  target.textContent = '';
}

async function api(path, options = {}) {
  const token = getToken();
  const headers = Object.assign({}, options.headers || {});
  if (token) headers['Authorization'] = `Bearer ${token}`;
  if (options.body && !(options.body instanceof Blob)) headers['Content-Type'] = 'application/json';
  const res = await fetch(path, Object.assign({}, options, { headers }));
  if (!res.ok) {
    let body = {};
    try { body = await res.json(); } catch (_e) { /* ignore */ }
    const err = new Error(body.error || `HTTP ${res.status}`);
    err.status = res.status;
    throw err;
  }
  if (res.status === 204) return null;
  return res.json();
}

// ---- Pairing ----

async function registerDevice() {
  hideError(ui.pairingError);
  try {
    const result = await api('/api/devices/register', {
      method: 'POST',
      body: JSON.stringify({ role: 'controller' }),
    });
    setToken(result.deviceToken);
    setDeviceId(result.deviceId);
    renderDeviceBadge();
    await checkPairing();
  } catch (e) {
    showError(ui.pairingError, `Registration failed: ${e.message}`);
  }
}

async function claimPairing() {
  hideError(ui.pairingError);
  const code = ui.codeInput.value.trim();
  if (!/^\d{6}$/.test(code)) {
    showError(ui.pairingError, 'Enter the 6-digit code shown on the recorder.');
    return;
  }
  try {
    const result = await api('/api/pairings/claim', {
      method: 'POST',
      body: JSON.stringify({ pairingCode: code }),
    });
    onPaired(result.recorderDeviceId || result.counterpartDeviceId);
  } catch (e) {
    if (e.status === 404) showError(ui.pairingError, 'Invalid or expired pairing code.');
    else if (e.status === 410) showError(ui.pairingError, 'That pairing code has expired.');
    else if (e.status === 409) showError(ui.pairingError, 'This recorder (or this control panel) is already paired with someone else.');
    else showError(ui.pairingError, `Pairing failed: ${e.message}`);
  }
}

async function unpairDevice(pairingId) {
  try {
    await api('/api/pairings/unpair', {
      method: 'POST',
      body: JSON.stringify({ pairingId }),
    });
  } catch (e) {
    // best-effort; fall through to reset the UI regardless
    console.warn('unpair request failed', e);
  }
  closeWebSocket();
  setLastCommandId(null);
  showPairingStep('enterCode');
  ui.statusSection.classList.add('hidden');
  ui.historySection.classList.add('hidden');
}

function showPairingStep(step) {
  ui.pairingUnregistered.classList.toggle('hidden', step !== 'unregistered');
  ui.pairingEnterCode.classList.toggle('hidden', step !== 'enterCode');
  ui.pairingPaired.classList.toggle('hidden', step !== 'paired');
}

function onPaired(recorderDeviceId) {
  showPairingStep('paired');
  ui.recorderId.textContent = recorderDeviceId ? recorderDeviceId.slice(0, 8) + '…' : 'unknown';
  ui.statusSection.classList.remove('hidden');
  ui.historySection.classList.remove('hidden');
  connectWebSocket();
  refreshHistory();
  if (lastCommandId) {
    // Don't assume idle until we've actually confirmed the last command's
    // outcome — a page reload mid-recording must not re-enable Start.
    recordingState = 'unknown';
    renderRecordingButtons();
    fetchCurrentCommandState();
  } else {
    recordingState = 'idle';
    renderRecordingButtons();
  }
}

async function checkPairing() {
  if (!getToken()) {
    showPairingStep('unregistered');
    return;
  }
  renderDeviceBadge();
  try {
    const pairing = await api('/api/pairings/me');
    onPaired(pairing.counterpartDeviceId);
  } catch (e) {
    if (e.status === 404) {
      showPairingStep('enterCode');
    } else if (e.status === 401) {
      clearToken();
      ui.deviceBadge.classList.add('hidden');
      showPairingStep('unregistered');
      showError(ui.pairingError, 'Your registration is no longer valid — please register again.');
    } else {
      showPairingStep('enterCode');
      showError(ui.pairingError, `Could not check pairing status: ${e.message}`);
    }
  }
}

// ---- Status / commands ----

function applyCommandState(commandId, state, failureReason) {
  if (commandId !== lastCommandId) return; // stale event for an old command — ignore
  const incomingRank = STATE_RANK[state] ?? -1;
  const currentRank = lastCommandStateSeen ? (STATE_RANK[lastCommandStateSeen] ?? -1) : -1;
  if (incomingRank < currentRank) return; // never move the shown state backwards
  lastCommandStateSeen = state;
  ui.lastCommandState.textContent = state;
  ui.lastCommandState.className = 'pill ' + (state === 'FAILED' || state === 'EXPIRED' ? 'failed' : 'ok');
  if (failureReason) {
    ui.lastErrorRow.style.display = '';
    ui.lastError.textContent = failureReason;
  } else {
    ui.lastErrorRow.style.display = 'none';
  }
  if (state === 'EXECUTED' || state === 'FAILED' || state === 'EXPIRED') {
    refreshHistory();
  }
  recordingState = deriveRecordingState(lastCommandType, state);
  renderRecordingButtons();
}

async function fetchCurrentCommandState() {
  if (!lastCommandId) return;
  try {
    const command = await api(`/api/commands/${lastCommandId}`);
    applyCommandState(command.commandId, command.state, command.failureReason);
  } catch (e) {
    console.warn('catch-up fetch failed', e);
  }
}

function startPolling() {
  if (pollTimer) return;
  pollTimer = setInterval(fetchCurrentCommandState, 10000);
}
function stopPolling() {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
}

async function sendCommand(type) {
  // Guard against a click slipping through (e.g. a very fast double-click
  // before the disabled attribute takes visual effect): refuse anything the
  // current state doesn't allow, same rule the buttons' disabled state encodes.
  const allowed = (type === 'START_RECORDING' && recordingState === 'idle') ||
    (type === 'STOP_RECORDING' && recordingState === 'recording');
  if (!allowed) return;

  const previousState = recordingState;
  recordingState = type === 'START_RECORDING' ? 'starting' : 'stopping';
  renderRecordingButtons();
  try {
    const result = await api('/api/commands', {
      method: 'POST',
      body: JSON.stringify({ type }),
    });
    // The POST response is deliberately minimal ({commandId, state, expiresAt},
    // no failureReason by design — this matches the backend's and both phone
    // apps' established contract). A WebSocket push for this exact command can
    // legitimately arrive before this fetch promise resolves (the backend
    // broadcasts synchronously before responding), so this code must never
    // blindly clear state based on the POST body alone — that would stomp a
    // correct, already-applied WS update in a straightforward race. Instead:
    // adopt the new command id, then always re-fetch the authoritative row
    // (GET includes failureReason); applyCommandState's rank-check makes the
    // final displayed value correct regardless of which source arrives last.
    lastCommandId = result.commandId;
    setLastCommandId(lastCommandId);
    lastCommandType = type;
    setLastCommandType(type);
    lastCommandStateSeen = null;
    ui.lastCommandState.textContent = result.state;
    ui.lastCommandState.className = 'pill unknown';
    ui.lastErrorRow.style.display = 'none';
    await fetchCurrentCommandState();
    // If the socket isn't confirmed live, start polling immediately so we're
    // not just waiting on a push that may never arrive.
    if (!wsConfirmed) startPolling();
  } catch (e) {
    // The request itself never reached the backend (network error, 403, etc.)
    // — nothing changed on the device, so revert to the state we were in
    // before this click rather than leaving both buttons stuck disabled.
    recordingState = previousState;
    renderRecordingButtons();
    if (e.status === 403) showError(ui.historyError, 'No active pairing — nothing to send the command to.');
    else showError(ui.historyError, `Failed to send command: ${e.message}`);
    setTimeout(() => hideError(ui.historyError), 4000);
  }
}

// ---- WebSocket (live status) with reconnect + polling fallback ----

function wsUrl() {
  const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws';
  return `${scheme}://${window.location.host}/ws?token=${encodeURIComponent(getToken())}`;
}

function connectWebSocket() {
  if (authRejected) return;
  closeWebSocket(/* keepAuthState */ true);
  try {
    ws = new WebSocket(wsUrl());
  } catch (e) {
    scheduleReconnect();
    return;
  }

  ws.onopen = () => {
    ui.liveIndicator.textContent = 'Connecting…';
    wsConfirmed = false;
    // Confirm the connection is "real" only after it survives a few seconds,
    // or once we receive an actual event — an auth failure closes the socket
    // again almost immediately after open, before either of those happens.
    wsStableTimer = setTimeout(confirmConnection, 5000);
  };

  ws.onmessage = (event) => {
    let msg;
    try { msg = JSON.parse(event.data); } catch (_e) { return; }
    confirmConnection();
    if (msg.type === 'command.updated') {
      applyCommandState(msg.commandId, msg.state, msg.failureReason);
    } else if (msg.type === 'device.status') {
      ui.recorderOnline.textContent = msg.recorderOnline ? 'online' : 'offline';
      ui.recorderOnline.className = 'pill ' + (msg.recorderOnline ? 'online' : 'offline');
    } else if (msg.type === 'recording.created') {
      refreshHistory();
    }
  };

  ws.onclose = (event) => {
    handleDisconnected(event.code);
  };
  ws.onerror = () => {
    // onclose follows; nothing extra to do here.
  };
}

function confirmConnection() {
  if (wsConfirmed) return;
  wsConfirmed = true;
  if (wsStableTimer) { clearTimeout(wsStableTimer); wsStableTimer = null; }
  wsBackoffMs = 1000;
  ui.liveIndicator.textContent = 'Live connection active.';
  // Catch up on anything that might have changed while we were (re)connecting.
  fetchCurrentCommandState();
  stopPolling();
}

function handleDisconnected(code) {
  if (wsStableTimer) { clearTimeout(wsStableTimer); wsStableTimer = null; }
  wsConfirmed = false;
  ui.recorderOnline.textContent = 'unknown';
  ui.recorderOnline.className = 'pill unknown';
  ui.liveIndicator.textContent = 'Reconnecting…';
  if (code === 4401) {
    authRejected = true;
    ui.liveIndicator.textContent = 'Credentials rejected — please register again.';
    stopPolling();
    return;
  }
  if (lastCommandId) startPolling();
  scheduleReconnect();
}

let reconnectTimer = null;
function scheduleReconnect() {
  if (authRejected) return;
  if (reconnectTimer) return;
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    connectWebSocket();
  }, wsBackoffMs);
  wsBackoffMs = Math.min(wsBackoffMs * 2, 30000);
}

function closeWebSocket(keepAuthState) {
  if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
  if (wsStableTimer) { clearTimeout(wsStableTimer); wsStableTimer = null; }
  if (ws) {
    ws.onclose = null;
    ws.onerror = null;
    try { ws.close(); } catch (_e) { /* ignore */ }
    ws = null;
  }
  if (!keepAuthState) { wsConfirmed = false; stopPolling(); }
}

// ---- History ----

function formatDuration(seconds) {
  if (seconds === null || seconds === undefined) return '—';
  const m = Math.floor(seconds / 60);
  const s = seconds % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

async function refreshHistory() {
  hideError(ui.historyError);
  try {
    const recordings = await api('/api/recordings');
    ui.historyBody.innerHTML = '';
    ui.historyEmpty.classList.toggle('hidden', recordings.length > 0);
    for (const rec of recordings) {
      const tr = document.createElement('tr');
      const created = new Date(rec.createdAt).toLocaleString();
      tr.innerHTML = `
        <td>${created}</td>
        <td>${rec.status}</td>
        <td>${formatDuration(rec.durationSeconds)}</td>
        <td>${rec.stopReason || '—'}</td>
        <td><a href="#" data-id="${rec.id}" class="download-link">Download</a></td>
      `;
      ui.historyBody.appendChild(tr);
    }
    ui.historyBody.querySelectorAll('.download-link').forEach((link) => {
      link.addEventListener('click', (ev) => {
        ev.preventDefault();
        downloadRecording(link.dataset.id);
      });
    });
  } catch (e) {
    showError(ui.historyError, `Could not load history: ${e.message}`);
  }
}

async function downloadRecording(id) {
  try {
    const res = await fetch(`/api/recordings/${id}/file`, {
      headers: { Authorization: `Bearer ${getToken()}` },
    });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const blob = await res.blob();
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `recording-${id}.m4a`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  } catch (e) {
    showError(ui.historyError, `Download failed: ${e.message}`);
  }
}

// ---- Wiring ----

ui.registerBtn.addEventListener('click', registerDevice);
ui.claimBtn.addEventListener('click', claimPairing);
ui.unpairBtn.addEventListener('click', () => {
  api('/api/pairings/me').then(
    (pairing) => unpairDevice(pairing.pairingId),
    () => unpairDevice(null)
  );
});
ui.startBtn.addEventListener('click', () => sendCommand('START_RECORDING'));
ui.stopBtn.addEventListener('click', () => sendCommand('STOP_RECORDING'));
ui.refreshHistoryBtn.addEventListener('click', refreshHistory);
ui.codeInput.addEventListener('keydown', (e) => { if (e.key === 'Enter') claimPairing(); });

// ---- Boot ----
checkPairing();
