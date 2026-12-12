package tech.tequity.record.recorder.service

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
import tech.tequity.record.common.network.ApiClient
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.HeartbeatRequest
import tech.tequity.record.recorder.BuildConfig
import tech.tequity.record.recorder.R
import tech.tequity.record.recorder.command.CommandExecutorHolder
import tech.tequity.record.recorder.pairing.AndroidTokenStore

internal const val REMOTE_CONTROL_CHANNEL_ID = "remote_control"
private const val CHANNEL_ID = REMOTE_CONTROL_CHANNEL_ID
private const val NOTIFICATION_ID = 1001
private const val HEARTBEAT_INTERVAL_MS = 30_000L
private const val TAG = "RemoteControlService"

/** Stop reason reported for a recording cut short because remote control was disarmed. */
const val STOP_REASON_REMOTE_CONTROL_DISABLED = "remote control disabled"

/**
 * Builds the persistent, ongoing notification that is shown for the entire lifetime of
 * [RemoteControlForegroundService]. This notification — and the system-drawn microphone privacy
 * indicator it is paired with — must NEVER be hidden, suppressed, or delayed: it is the user's
 * only on-device signal that a remote-control (and therefore microphone-capable) channel is
 * active. Do not look for ways to minimize its visibility.
 *
 * [recording] selects the content: "armed, idle" vs. "actively recording right now".
 */
fun buildRemoteControlNotification(context: Context, recording: Boolean = false): Notification {
    ensureNotificationChannel(context)
    return NotificationCompat.Builder(context, CHANNEL_ID)
        .setContentTitle(
            context.getString(
                if (recording) R.string.remote_control_notification_recording_title
                else R.string.remote_control_notification_title
            )
        )
        .setContentText(
            context.getString(
                if (recording) R.string.remote_control_notification_recording_text
                else R.string.remote_control_notification_text
            )
        )
        .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(NotificationCompat.PRIORITY_LOW)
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
 * Foreground service that keeps the recorder device reachable for remote control: it shows the
 * mandatory ongoing notification (see [buildRemoteControlNotification]) for as long as it runs,
 * and periodically reports liveness to the backend via [ApiService.heartbeat].
 *
 * [isRunning] reflects the actual, real process-level running state of this service (a static
 * [AtomicBoolean] flipped in [onCreate]/[onDestroy]) rather than a cached preference, so the UI
 * correctly shows "disabled" after the OS kills the process instead of a stale "enabled".
 *
 * Arming rules (consent): the service refuses to arm — it stops itself right after the
 * mandatory `startForeground` call — if the notification can't be seen
 * ([RemoteControlNotificationGate.notificationsVisible]), and it re-checks that on every
 * heartbeat tick, disarming if the user has since revoked notification access or blocked the
 * channel. Whenever it is destroyed while armed it stops any active recording (reported with
 * [STOP_REASON_REMOTE_CONTROL_DISABLED]); `CommandExecutor` refuses START unless it is running.
 */
class RemoteControlForegroundService : Service() {

    private val heartbeatScheduler = HeartbeatScheduler(intervalMs = HEARTBEAT_INTERVAL_MS)

    override fun onCreate() {
        super.onCreate()

        // startForeground must always be called promptly after startForegroundService(), even if
        // we're about to refuse to arm — stopping first would crash with
        // ForegroundServiceDidNotStartInTimeException.
        val notification = buildRemoteControlNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (!RemoteControlNotificationGate.notificationsVisible(this)) {
            Log.w(TAG, "Remote control notification is not visible; refusing to arm")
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
     * revoked POST_NOTIFICATIONS or blocked the channel since the service started, disarms:
     * refuses further STARTs immediately and stops the service (whose [onDestroy] stops any
     * active recording). Returns whether the service is still armed.
     */
    internal fun onHeartbeatTick(): Boolean {
        if (RemoteControlNotificationGate.notificationsVisible(this)) return true
        Log.w(TAG, "Remote control notification is no longer visible; disarming")
        disarm()
        stopSelf()
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!RemoteControlNotificationGate.notificationsVisible(this)) {
            disarm()
            stopSelf()
        }
        // Not sticky: if the OS kills the process, remote control stays off until the owner
        // reopens the app and re-enables it (spec), and we avoid a restart loop on Android 14
        // where restarting a microphone FGS from the background is disallowed.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        heartbeatScheduler.stop()
        disarm()
        super.onDestroy()
    }

    /** Marks remote control as off and stops any active recording. Idempotent. */
    private fun disarm() {
        if (running.getAndSet(false)) {
            CommandExecutorHolder.onRemoteControlDisarmed(STOP_REASON_REMOTE_CONTROL_DISABLED)
        }
    }

    companion object {
        private val running = AtomicBoolean(false)

        /**
         * Reflects the actual, real process-level running state of this service rather than a
         * cached [android.content.SharedPreferences] toggle, so that after an OS kill the UI
         * correctly observes "disabled" rather than a stale "enabled" value.
         */
        fun isRunning(context: Context): Boolean = running.get()

        /**
         * Whether a START command may begin recording right now: the service is running (armed)
         * and its notification is currently visible. The visibility check closes the window
         * between the user hiding the notification and the next heartbeat tick disarming.
         */
        fun isArmed(context: Context): Boolean =
            isRunning(context) && RemoteControlNotificationGate.notificationsVisible(context)

        /**
         * Updates the ongoing notification in place (same ID) to show whether a recording is in
         * progress. A no-op if the service isn't running (there's no notification to update).
         */
        fun updateRecordingState(context: Context, recording: Boolean) {
            if (!isRunning(context)) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildRemoteControlNotification(context, recording))
        }

        fun start(context: Context) {
            val intent = Intent(context, RemoteControlForegroundService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RemoteControlForegroundService::class.java)
            context.stopService(intent)
        }
    }
}
