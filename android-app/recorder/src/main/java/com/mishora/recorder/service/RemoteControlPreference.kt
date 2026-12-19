package com.mishora.recorder.service

import android.content.Context

private const val PREFS_NAME = "remote_control"
private const val KEY_ENABLED = "enabled"

/**
 * Whether the device owner has turned remote control on, persisted across app restarts and
 * independent of whether a recording is happening right now.
 *
 * This is the sole source of truth for "is remote control on". Unlike an earlier design, no
 * foreground service runs continuously while idle to represent this state — doing so would force a
 * notification to stay visible the whole time (an Android hard rule: a running foreground service
 * must show a notification). Instead the service, and therefore any notification, exists only
 * while a recording is actually in progress. Remote START commands still reach a backgrounded /
 * swiped-away app because the backend sends them as high-priority FCM messages, which grant the
 * app a short Android power-allowlist window in which it may start that foreground service from
 * the background (see RemoteControlForegroundService's class doc).
 */
object RemoteControlPreference {

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /**
     * Whether a START command may begin recording right now: remote control is on AND the
     * mandatory notification can actually be shown. Checked fresh on every command rather than
     * cached, so revoking notification access takes effect on the very next START attempt even
     * though nothing is continuously running to detect that change proactively.
     */
    fun isArmed(context: Context): Boolean =
        isEnabled(context) && RemoteControlNotificationGate.notificationsVisible(context)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
