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
import tech.tequity.record.recorder.R
import tech.tequity.record.recorder.pairing.AndroidTokenStore

private const val CHANNEL_ID = "remote_control"
private const val NOTIFICATION_ID = 1001
private const val HEARTBEAT_INTERVAL_MS = 30_000L
private const val TAG = "RemoteControlService"

/**
 * TODO(task-8): base URL and DI wiring will be finalized when the app is fully wired together;
 * this placeholder mirrors the one in [tech.tequity.record.recorder.MainActivity].
 */
private const val BACKEND_BASE_URL = "https://record.tequity.tech/"

/**
 * Builds the persistent, ongoing notification that is shown for the entire lifetime of
 * [RemoteControlForegroundService]. This notification — and the system-drawn microphone privacy
 * indicator it is paired with — must NEVER be hidden, suppressed, or delayed: it is the user's
 * only on-device signal that a remote-control (and therefore microphone-capable) channel is
 * active. Do not look for ways to minimize its visibility.
 */
fun buildRemoteControlNotification(context: Context): Notification {
    ensureNotificationChannel(context)
    return NotificationCompat.Builder(context, CHANNEL_ID)
        .setContentTitle(context.getString(R.string.remote_control_notification_title))
        .setContentText(context.getString(R.string.remote_control_notification_text))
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
 */
class RemoteControlForegroundService : Service() {

    private val heartbeatScheduler = HeartbeatScheduler(intervalMs = HEARTBEAT_INTERVAL_MS)

    override fun onCreate() {
        super.onCreate()
        running.set(true)

        val notification = buildRemoteControlNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val tokenStore = AndroidTokenStore(applicationContext)
        val apiService = ApiClient.create(BACKEND_BASE_URL) { tokenStore.get() }

        heartbeatScheduler.start {
            try {
                apiService.heartbeat(HeartbeatRequest(remoteControlEnabled = true))
            } catch (e: Exception) {
                Log.w(TAG, "Heartbeat failed", e)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        heartbeatScheduler.stop()
        running.set(false)
        super.onDestroy()
    }

    companion object {
        private val running = AtomicBoolean(false)

        /**
         * Reflects the actual, real process-level running state of this service rather than a
         * cached [android.content.SharedPreferences] toggle, so that after an OS kill the UI
         * correctly observes "disabled" rather than a stale "enabled" value.
         */
        fun isRunning(context: Context): Boolean = running.get()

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
