package tech.tequity.record.recorder

import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Guards the manifest permissions the remote-control foreground service depends on. In
 * particular, on API 33+ `POST_NOTIFICATIONS` must be declared (and granted at runtime) for ANY
 * notification — including a foreground-service notification — to actually display; without it,
 * the mandatory "remote control enabled" notification could silently fail to show even though
 * `startForeground()` itself succeeds.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidManifestPermissionsTest {

    @Test
    fun `manifest declares the permissions the remote-control service requires`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val requestedPermissions = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions
            ?.toList()
            .orEmpty()

        assertTrue(
            "RECORD_AUDIO must be declared",
            requestedPermissions.contains(android.Manifest.permission.RECORD_AUDIO)
        )
        assertTrue(
            "FOREGROUND_SERVICE must be declared",
            requestedPermissions.contains("android.permission.FOREGROUND_SERVICE")
        )
        assertTrue(
            "FOREGROUND_SERVICE_MICROPHONE must be declared",
            requestedPermissions.contains("android.permission.FOREGROUND_SERVICE_MICROPHONE")
        )
        assertTrue(
            "POST_NOTIFICATIONS must be declared so the mandatory ongoing notification can " +
                "display on API 33+",
            requestedPermissions.contains("android.permission.POST_NOTIFICATIONS")
        )
    }
}
