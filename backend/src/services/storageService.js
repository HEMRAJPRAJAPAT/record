const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

// All recordings live on local disk under this directory. Relative paths
// returned by `save` (and accepted by `read`) are always relative to here,
// never an absolute path — callers never need to know the base directory,
// and nothing outside this module ever has to join against it.
const BASE_DIR = path.join(__dirname, '../../data/recordings');

const MAX_RECORDING_DURATION_SECONDS = 7200;

function ensureBaseDir() {
  fs.mkdirSync(BASE_DIR, { recursive: true });
}

// Saves `buffer` under a unique filename derived from `filename` (so two
// uploads named e.g. "clip.m4a" never collide or overwrite each other), and
// resolves with the path *relative to BASE_DIR* that should be persisted
// (e.g. in `recordings.file_path`) and later passed back to `read`.
async function save(buffer, filename) {
  ensureBaseDir();
  const ext = path.extname(filename || '');
  const base = path.basename(filename || 'recording', ext);
  const safeBase = base.replace(/[^a-zA-Z0-9_-]/g, '_');
  const uniqueName = `${crypto.randomUUID()}-${safeBase}${ext}`;

  await fs.promises.writeFile(path.join(BASE_DIR, uniqueName), buffer);

  return uniqueName;
}

// Returns a readable stream for a path previously returned by `save`.
function read(relativePath) {
  return fs.createReadStream(path.join(BASE_DIR, relativePath));
}

module.exports = {
  MAX_RECORDING_DURATION_SECONDS,
  save,
  read,
};
