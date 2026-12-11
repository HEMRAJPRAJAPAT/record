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

// Deletes a file previously returned by `save` - used to clean up an
// orphaned upload when a later step (e.g. the DB insert recording its
// metadata) fails after the file was already written to disk. Resolves
// even if the file is already gone, since the goal is simply "no orphan
// remains", not reporting on whether one happened to already be cleaned up.
async function remove(relativePath) {
  try {
    await fs.promises.unlink(path.join(BASE_DIR, relativePath));
  } catch (err) {
    if (err.code !== 'ENOENT') {
      throw err;
    }
  }
}

module.exports = {
  MAX_RECORDING_DURATION_SECONDS,
  save,
  read,
  remove,
};
