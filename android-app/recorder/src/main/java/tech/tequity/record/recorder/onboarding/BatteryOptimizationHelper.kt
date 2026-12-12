package tech.tequity.record.recorder.onboarding

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * Wraps the platform's battery-optimization-exemption APIs. A device that aggressively kills
 * background processes to save battery can silently tear down the remote-control foreground
 * service; exempting this app's package from those optimizations keeps it alive so remote
 * recording commands keep arriving. See `docs/oem-battery-settings.md` for OEMs (Xiaomi, Oppo,
 * Vivo, Samsung, ...) whose custom battery managers require additional manual steps beyond what
 * this standard Android API covers.
 */
object BatteryOptimizationHelper {

    /**
     * Returns true if this app's package is already exempt from battery optimizations (i.e. the
     * OS will not restrict it in Doze/App Standby). Reads live from [PowerManager] every call.
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Launches the system dialog that lets the user grant this app's package an exemption from
     * battery optimizations (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`). The user must
     * confirm the system dialog themselves; this only starts that flow.
     */
    fun requestIgnoreBatteryOptimizations(activity: Activity) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${activity.packageName}")
        }
        activity.startActivity(intent)
    }
}
