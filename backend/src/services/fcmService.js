const fs = require('fs');

// Lazily initialized firebase-admin app. We deliberately avoid requiring
// real Firebase credentials at module load time: the backend (and all
// non-FCM tests) must be able to start without FIREBASE_SERVICE_ACCOUNT_PATH
// set. Initialization is attempted only on the first real send.
//
// Uses firebase-admin's modular imports (firebase-admin/app,
// firebase-admin/messaging), NOT the old namespaced `admin.credential.cert` /
// `admin.messaging()` API. That older surface was removed in firebase-admin
// v12+: calling it on a real (non-mocked) install throws
// "Cannot read properties of undefined" deep inside the SDK, a failure mode
// that only ever showed up against the real library, since the test suite's
// mock of the old shape let `jest.mock` paper over the real API having
// moved — exactly the same class of bug as this project's earlier JSON
// field-name mismatches, just one level lower (a dependency's own contract,
// not ours). Confirmed against the real Firebase project before and after
// this fix.
let firebaseApp = null;
let messagingClient = null;

/**
 * Loads the Firebase service-account credentials, supporting two environments:
 *
 * - Hosted (e.g. Render): there is no file to point at, so the whole service
 *   account JSON is pasted directly into an env var. We accept either
 *   FIREBASE_SERVICE_ACCOUNT_JSON (preferred for this case) or, for
 *   convenience, FIREBASE_SERVICE_ACCOUNT_PATH when its value looks like JSON
 *   (starts with '{') rather than a path.
 * - Local dev: FIREBASE_SERVICE_ACCOUNT_PATH is a path to a .json file on disk,
 *   which we read.
 *
 * This is why the hosted deploy previously failed with "ENAMETOOLONG": the raw
 * JSON content was being passed to fs.readFileSync as if it were a file path.
 */
function loadServiceAccount() {
  const inlineJson = process.env.FIREBASE_SERVICE_ACCOUNT_JSON;
  if (inlineJson && inlineJson.trim().startsWith('{')) {
    return JSON.parse(inlineJson);
  }

  const pathOrJson = process.env.FIREBASE_SERVICE_ACCOUNT_PATH;
  if (!pathOrJson) {
    throw new Error(
      'Set FIREBASE_SERVICE_ACCOUNT_JSON (the service-account JSON) or ' +
        'FIREBASE_SERVICE_ACCOUNT_PATH (a path to the JSON file); neither is set.'
    );
  }

  // Tolerate the JSON being pasted into FIREBASE_SERVICE_ACCOUNT_PATH too, so a
  // hosted deploy configured that way still works instead of trying to open the
  // JSON as a filename.
  if (pathOrJson.trim().startsWith('{')) {
    return JSON.parse(pathOrJson);
  }

  return JSON.parse(fs.readFileSync(pathOrJson, 'utf8'));
}

function getMessagingClient() {
  if (messagingClient) {
    return messagingClient;
  }

  const { initializeApp, cert, getApps } = require('firebase-admin/app');
  const { getMessaging } = require('firebase-admin/messaging');

  const serviceAccount = loadServiceAccount();

  firebaseApp = getApps().length
    ? getApps()[0]
    : initializeApp({ credential: cert(serviceAccount) });

  messagingClient = getMessaging(firebaseApp);
  return messagingClient;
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
    const messaging = getMessagingClient();

    await messaging.send({
      token: fcmToken,
      data: {
        commandId: String(payload.commandId),
        type: String(payload.type),
      },
      android: {
        // High priority is REQUIRED, not a nice-to-have. A normal-priority data
        // message does NOT place the recorder app on Android's short-lived power
        // temp-allowlist, so when the app is in the background (e.g. swiped away)
        // it is forbidden from starting the microphone foreground service and the
        // command fails with ForegroundServiceStartNotAllowedException. A
        // high-priority message grants that allowlist window (~10s) during which
        // the app may start the foreground service from the background — which is
        // exactly what the recorder does on a START_RECORDING push. This is the
        // documented Android exemption that makes remote-triggered recording work
        // without a persistent idle notification.
        priority: 'high',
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
