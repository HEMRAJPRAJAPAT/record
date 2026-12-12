package tech.tequity.record.recorder.service

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Decides whether the mandatory "remote control" notification can actually be seen by the user.
 * Remote control must never be armed (and a recording never started) while it can't: the
 * notification is the user's on-device signal that this device can be recorded remotely.
 */
object RemoteControlNotificationGate {

    /**
     * True only if all of these hold:
     * - API 33+: the `POST_NOTIFICATIONS` runtime permission is granted (pre-33 there is no such
     *   permission, so this check is skipped);
     * - notifications are enabled for the app as a whole;
     * - the "remote_control" channel, if it exists yet, has not been set to
     *   [NotificationManager.IMPORTANCE_NONE] (blocked) by the user. A not-yet-created channel
     *   counts as visible: it is created at [NotificationManager.IMPORTANCE_LOW] on first use.
     */
    fun notificationsVisible(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return false
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = manager.getNotificationChannel(REMOTE_CONTROL_CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Intent opening this app's notification settings, so the user can re-enable them. */
    fun appNotificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
}
