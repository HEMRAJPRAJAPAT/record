const fs = require('fs');

// Lazily initialized firebase-admin app. We deliberately avoid requiring
// real Firebase credentials at module load time: the backend (and all
// non-FCM tests) must be able to start without FIREBASE_SERVICE_ACCOUNT_PATH
// set. Initialization is attempted only on the first real send.
let app = null;

function getApp() {
  if (app) {
    return app;
  }

  // require() is deferred to here (rather than hoisted to the top of the
  // file) only as a stylistic mirror of the lazy-init intent; firebase-admin
  // itself does no network I/O or credential loading at require() time, so
  // this is mostly about keeping all FCM-specific setup in one place.
  const admin = require('firebase-admin');

  const serviceAccountPath = process.env.FIREBASE_SERVICE_ACCOUNT_PATH;
  if (!serviceAccountPath) {
    throw new Error(
      'FIREBASE_SERVICE_ACCOUNT_PATH is not set; cannot initialize firebase-admin'
    );
  }

  const serviceAccount = JSON.parse(fs.readFileSync(serviceAccountPath, 'utf8'));

  if (!admin.apps.length) {
    admin.initializeApp({
      credential: admin.credential.cert(serviceAccount),
    });
  }

  app = admin;
  return app;
}

/**
 * Send a data-only push notification to a recorder device via FCM.
 *
 * @param {string} fcmToken - the recorder device's FCM registration token
 * @param {{ commandId: string, type: string }} payload
 * @returns {Promise<{ success: boolean, error?: string }>}
 */
async function sendCommand(fcmToken, payload) {
  try {
    const admin = getApp();

    await admin.messaging().send({
      token: fcmToken,
      data: {
        commandId: String(payload.commandId),
        type: String(payload.type),
      },
    });

    return { success: true };
  } catch (err) {
    return { success: false, error: err.message };
  }
}

module.exports = {
  sendCommand,
};
