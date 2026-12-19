package com.mishora.recorder.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean
import com.mishora.common.network.ApiClient
import com.mishora.common.network.ApiService
import com.mishora.common.network.HeartbeatRequest
import com.mishora.recorder.BuildConfig
import com.mishora.recorder.R
import com.mishora.recorder.command.CommandExecutorHolder
import com.mishora.recorder.pairing.AndroidTokenStore

internal const val REMOTE_CONTROL_CHANNEL_ID = "remote_control"
private const val CHANNEL_ID = REMOTE_CONTROL_CHANNEL_ID
private const val NOTIFICATION_ID = 1001
private const val HEARTBEAT_INTERVAL_MS = 30_000L
private const val TAG = "RemoteControlService"

/** Stop reason reported for a recording cut short because remote control was disarmed. */
const val STOP_REASON_REMOTE_CONTROL_DISABLED = "remote control disabled"

/**
 * Builds the mandatory notification shown for as long as a recording is actually in progress —
 * and, paired with it, the system-drawn microphone privacy indicator. Both must NEVER be hidden,
 * suppressed, or delayed while recording is active: this is the user's only on-device signal that
 * the microphone is in use right now. Silent by design (no sound/vibration) — the visible, honest
 * status text is what matters, not an alert tone.
 */
fun buildRemoteControlNotification(context: Context): Notification {
    ensureNotificationChannel(context)
    return NotificationCompat.Builder(context, CHANNEL_ID)
        .setContentTitle(context.getString(R.string.remote_control_notification_recording_title))
        .setContentText(context.getString(R.string.remote_control_notification_recording_text))
        .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setSilent(true)
        .setOngoing(true)
        .build()
}

private fun ensureNotificationChannel(context: Context) {
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (manager.getNotificationChannel(CHANNEL_ID) == null) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.remote_control_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }
}

/**
 * Foreground service that exists ONLY while a recording is actually in progress. It is started
 * fresh (via [start]) the moment a recording begins and stopped (via [stop]) the moment it ends,
 * rather than running continuously while remote control is merely turned on
 * ([RemoteControlPreference] tracks that separately, with no process or notification attached).
 * The upshot is the behaviour the device owner asked for: NO notification at all while idle, a
 * notification only while actually recording.
 *
 * Why this is safe to start from the background. A START_RECORDING push is delivered as a
 * HIGH-PRIORITY FCM message (see the backend's fcmService). Android places the receiving app on a
 * short-lived power temp-allowlist for a high-priority message, and that allowlist is one of the
 * documented exemptions that permits calling `startForegroundService()` from the background — the
 * same mechanism VoIP/calling apps rely on to show an incoming-call UI from a push. The recorder
 * calls [start] synchronously from `onMessageReceived` (see
 * [com.mishora.recorder.fcm.RecorderFcmService]), well within that window.
 *
 * This is the crucial difference from two earlier attempts that failed: a NORMAL-priority data
 * message does not grant that allowlist, so starting the service from the background was denied
 * (`ForegroundServiceStartNotAllowedException` / `Background started FGS: Disallowed ... uidState:
 * RCVR; tempAllowListReason:<null>`). The fix was the message priority, not keeping a service (and
 * its notification) alive the whole time.
 */
class RemoteControlForegroundService : Service() {

    private val heartbeatScheduler = HeartbeatScheduler(intervalMs = HEARTBEAT_INTERVAL_MS)

    override fun onCreate() {
        super.onCreate()
        instanceRef = this

        // Must be called promptly after startForegroundService() — skipping it would crash with
        // ForegroundServiceDidNotStartInTimeException.
        val notification = buildRemoteControlNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        // Defense in depth: CommandExecutor already checks RemoteControlPreference.isArmed before
        // this service is ever started, so this should never trip — but if it somehow does, never
        // leave a recording running with no visible notification to show for it.
        if (!RemoteControlNotificationGate.notificationsVisible(this)) {
            Log.w(TAG, "Remote control notification is not visible; refusing to run")
            stopSelf()
            return
        }
        running.set(true)

        val tokenStore = AndroidTokenStore(applicationContext)
        val apiService = ApiClient.create(BuildConfig.BACKEND_BASE_URL) { tokenStore.get() }

        heartbeatScheduler.start {
            if (!onHeartbeatTick()) return@start
            try {
                apiService.heartbeat(HeartbeatRequest(remoteControlEnabled = true))
            } catch (e: Exception) {
                Log.w(TAG, "Heartbeat failed", e)
            }
        }
    }

    /**
     * Re-checks, on every heartbeat, that the notification is still visible. If the user has
     * revoked POST_NOTIFICATIONS or blocked the channel since recording started, disarms: stops
     * the active recording immediately and stops this service. Returns whether still armed.
     */
    internal fun onHeartbeatTick(): Boolean {
        if (RemoteControlNotificationGate.notificationsVisible(this)) return true
        Log.w(TAG, "Remote control notification is no longer visible; disarming")
        disarm()
        stopSelf()
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Not sticky: if the OS kills the process mid-recording, it does not come back on its
        // own, and we avoid a restart loop on Android 14 where restarting a microphone FGS from
        // the background is disallowed.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        heartbeatScheduler.stop()
        disarm()
        if (instanceRef === this) instanceRef = null
        super.onDestroy()
    }

    /** Marks this recording session as over and, if it hadn't already, reports it stopped. Idempotent. */
    private fun disarm() {
        if (running.getAndSet(false)) {
            CommandExecutorHolder.onRemoteControlDisarmed(STOP_REASON_REMOTE_CONTROL_DISABLED)
        }
    }

    companion object {
        private val running = AtomicBoolean(false)

        @Volatile
        private var instanceRef: RemoteControlForegroundService? = null

        /** Whether a recording is currently in progress (this service is alive). */
        fun isRunning(context: Context): Boolean = running.get()

        /**
         * Starts this service — and its mandatory notification — immediately. Call only once
         * recording is actually about to begin, and only synchronously in response to a
         * high-priority push while the app is backgrounded (see class doc for why that is what
         * makes starting from the background legal).
         */
        fun start(context: Context) {
            val intent = Intent(context, RemoteControlForegroundService::class.java)
            context.startForegroundService(intent)
        }

        /** Stops this service and removes its notification immediately. */
        fun stop(context: Context) {
            val intent = Intent(context, RemoteControlForegroundService::class.java)
            context.stopService(intent)
        }
    }
}
