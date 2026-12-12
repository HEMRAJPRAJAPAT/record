package tech.tequity.record.recorder.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import tech.tequity.record.recorder.R
import tech.tequity.record.recorder.service.RemoteControlForegroundService

/**
 * One-time, first-run setup wizard shown before any device pairing. Unlike [MainActivity]'s
 * ongoing day-to-day permission/remote-control affordances, this walks a new user through the
 * three things the app needs, strictly in this order:
 *
 *  1. Grant runtime permissions (microphone, and notifications on API 33+)
 *  2. Enable the remote-control foreground service
 *  3. Exempt the app from battery optimizations, so the OS doesn't silently kill that service
 *
 * It deliberately owns its own [ActivityResultContracts.RequestMultiplePermissions] launcher
 * instance rather than reusing or modifying [tech.tequity.record.recorder.MainActivity]'s -
 * launchers are activity-scoped, and this activity's lifecycle (shown once, then finished) is
 * independent of MainActivity's.
 */
class OnboardingActivity : ComponentActivity() {

    private lateinit var stepTitle: TextView
    private lateinit var stepDescription: TextView
    private lateinit var actionButton: Button
    private lateinit var skipButton: Button

    private val requestPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            renderCurrentStep()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildLayout())
        renderCurrentStep()
    }

    override fun onResume() {
        super.onResume()
        // The remote-control and battery-optimization steps both hand off to the OS (a toggle
        // click, or the system's battery-optimization dialog) and return here via onResume rather
        // than an activity result, so re-evaluate the current step every time we come back.
        renderCurrentStep()
    }

    private fun buildLayout(): View {
        val padding = (24 * resources.displayMetrics.density).toInt()

        stepTitle = TextView(this)
        stepDescription = TextView(this)
        actionButton = Button(this).apply {
            setOnClickListener { onActionClicked() }
        }
        skipButton = Button(this).apply {
            text = getString(R.string.onboarding_finish)
            setOnClickListener { finishOnboarding() }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(padding, padding, padding, padding)
            addView(TextView(this@OnboardingActivity).apply {
                text = getString(R.string.onboarding_title)
            })
            addView(stepTitle)
            addView(stepDescription)
            addView(actionButton)
            addView(skipButton)
        }
    }

    private fun onActionClicked() {
        when (currentStep()) {
            Step.PERMISSIONS -> requestPermissions.launch(requiredRuntimePermissions())
            Step.REMOTE_CONTROL -> {
                RemoteControlForegroundService.start(this)
                renderCurrentStep()
            }
            Step.BATTERY_OPTIMIZATION -> BatteryOptimizationHelper.requestIgnoreBatteryOptimizations(this)
            Step.DONE -> finishOnboarding()
        }
    }

    private fun renderCurrentStep() {
        when (currentStep()) {
            Step.PERMISSIONS -> {
                stepTitle.text = getString(R.string.onboarding_step_permissions_title)
                stepDescription.text = getString(R.string.onboarding_step_permissions_description)
                actionButton.text = getString(R.string.onboarding_grant_permissions)
                actionButton.isEnabled = true
            }
            Step.REMOTE_CONTROL -> {
                stepTitle.text = getString(R.string.onboarding_step_remote_control_title)
                stepDescription.text = getString(R.string.onboarding_step_remote_control_description)
                actionButton.text = getString(R.string.onboarding_enable_remote_control)
                actionButton.isEnabled = true
            }
            Step.BATTERY_OPTIMIZATION -> {
                stepTitle.text = getString(R.string.onboarding_step_battery_title)
                stepDescription.text = getString(R.string.onboarding_step_battery_description)
                actionButton.text = getString(R.string.onboarding_disable_battery_optimization)
                actionButton.isEnabled = true
            }
            Step.DONE -> {
                stepTitle.text = ""
                stepDescription.text = getString(R.string.onboarding_remote_control_enabled)
                actionButton.text = getString(R.string.onboarding_finish)
                actionButton.isEnabled = true
                finishOnboarding()
            }
        }
    }

    /**
     * Determines which step still needs the user's attention, in the fixed order
     * permissions -> remote control -> battery optimization, by inspecting live system state
     * rather than any cached "step N done" flag - so returning from Settings (or from a denied
     * permission dialog) always re-evaluates correctly.
     */
    private fun currentStep(): Step = when {
        !hasAllRequiredPermissions() -> Step.PERMISSIONS
        !RemoteControlForegroundService.isRunning(this) -> Step.REMOTE_CONTROL
        !BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this) -> Step.BATTERY_OPTIMIZATION
        else -> Step.DONE
    }

    private fun hasAllRequiredPermissions(): Boolean =
        requiredRuntimePermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun requiredRuntimePermissions(): Array<String> {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions.toTypedArray()
    }

    private fun finishOnboarding() {
        markOnboardingComplete(this)
        finish()
    }

    private enum class Step {
        PERMISSIONS,
        REMOTE_CONTROL,
        BATTERY_OPTIMIZATION,
        DONE,
    }

    companion object {
        private const val PREFS_NAME = "onboarding"
        private const val KEY_COMPLETE = "onboarding_complete"

        private fun prefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        /** Whether the first-run onboarding wizard has already been completed (or skipped). */
        fun isOnboardingComplete(context: Context): Boolean =
            prefs(context).getBoolean(KEY_COMPLETE, false)

        private fun markOnboardingComplete(context: Context) {
            prefs(context).edit().putBoolean(KEY_COMPLETE, true).apply()
        }

        /** Starts the onboarding wizard. Intended for first launch only; see [isOnboardingComplete]. */
        fun start(context: Context) {
            context.startActivity(
                Intent(context, OnboardingActivity::class.java).apply {
                    if (context !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
            )
        }
    }
}
