package tech.tequity.record.recorder.onboarding

import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Verifies that [BatteryOptimizationHelper.isIgnoringBatteryOptimizations] genuinely reads the
 * exemption state from [PowerManager] (via Robolectric's shadow) rather than returning a
 * hardcoded or cached value.
 */
@RunWith(RobolectricTestRunner::class)
class BatteryOptimizationHelperTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val packageName: String = context.packageName
    private val powerManager: PowerManager =
        context.getSystemService(Context.POWER_SERVICE) as PowerManager

    @Test
    fun `isIgnoringBatteryOptimizations reflects what PowerManager reports`() {
        shadowOf(powerManager).setIgnoringBatteryOptimizations(packageName, true)
        assertTrue(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context))
    }

    @Test
    fun `isIgnoringBatteryOptimizations reflects false when not exempted`() {
        shadowOf(powerManager).setIgnoringBatteryOptimizations(packageName, false)
        assertFalse(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context))
    }
}
