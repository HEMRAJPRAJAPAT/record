package com.mishora.recorder

import android.Manifest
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
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import com.mishora.common.network.ApiClient
import com.mishora.recorder.fcm.currentFcmToken
import com.mishora.recorder.onboarding.OnboardingActivity
import com.mishora.recorder.pairing.AndroidTokenStore
import com.mishora.recorder.pairing.PairingUiState
import com.mishora.recorder.pairing.PairingViewModel
import com.mishora.recorder.command.CommandExecutorHolder
import com.mishora.recorder.service.RemoteControlNotificationGate
import com.mishora.recorder.service.RemoteControlPreference
import com.mishora.recorder.service.STOP_REASON_REMOTE_CONTROL_DISABLED

/**
 * Entry point screen for the recorder device: lets the user register the device and pair it
 * with a controller, rendering each [PairingUiState] as it changes, and lets the user grant the
 * microphone permission and toggle the remote-control foreground service on/off.
 */
class MainActivity : ComponentActivity() {

    // Activity-scoped; cancelled in onDestroy since this is a plain ComponentActivity (no
    // lifecycleScope dependency has been added to this module yet).
    private val activityScope = CoroutineScope(Dispatchers.Main.immediate + Job())

    private lateinit var viewModel: PairingViewModel

    private lateinit var statusText: TextView
    private lateinit var registerButton: Button
    private lateinit var startPairingButton: Button
    private lateinit var remoteControlToggleButton: Button
    private lateinit var remoteControlStatusText: TextView
    private lateinit var notificationSettingsButton: Button

    // Requests RECORD_AUDIO (required on all supported API levels) together with
    // POST_NOTIFICATIONS on API 33+ (required there for ANY notification, including a
    // foreground-service one, to actually display) — both are asked for up front, before the
    // service is started, since without POST_NOTIFICATIONS the mandatory "remote control enabled"
    // notification could otherwise silently fail to show. The service is only started if the
    // notification will actually be visible (see canArmRemoteControl).
    private val requestRemoteControlPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            if (canArmRemoteControl()) {
                RemoteControlPreference.setEnabled(this, true)
            }
            renderRemoteControlToggle()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // First-run only: walk the user through permission grant -> enable remote control ->
        // battery optimization exemption before they ever see the day-to-day pairing screen
        // below. This is a one-time wizard (OnboardingActivity), separate from and unrelated to
        // this activity's own ongoing permission/remote-control handling further down.
        if (!OnboardingActivity.isOnboardingComplete(this)) {
            OnboardingActivity.start(this)
        }

        // Retained across configuration changes by the ViewModelStore, so rotation doesn't
        // reset the pairing flow.
        viewModel = ViewModelProvider(
            this,
            viewModelFactory {
                initializer {
                    val tokenStore = AndroidTokenStore(applicationContext)
                    val api = ApiClient.create(BuildConfig.BACKEND_BASE_URL) { tokenStore.get() }
                    PairingViewModel(api, tokenStore, fcmTokenProvider = { currentFcmToken() })
                }
            }
        )[PairingViewModel::class.java]

        setContentView(buildLayout())

        registerButton.setOnClickListener { viewModel.register() }
        startPairingButton.setOnClickListener { viewModel.startPairing() }
        remoteControlToggleButton.setOnClickListener { onRemoteControlToggleClicked() }
        notificationSettingsButton.setOnClickListener {
            startActivity(RemoteControlNotificationGate.appNotificationSettingsIntent(this))
        }

        activityScope.launch {
            viewModel.state.collect { state -> render(state) }
        }

        // Shown once per app open (only after first-run setup is done). A full-screen, honest
        // "About" screen describing what Mishora is. It intentionally has a working Close button
        // and the back button still dismisses it: the person using this phone must never be
        // trapped on a screen they can't leave.
        if (OnboardingActivity.isOnboardingComplete(this)) {
            showAboutDialog()
        }
    }

    private var aboutDialog: android.app.Dialog? = null

    private fun showAboutDialog() {
        if (aboutDialog?.isShowing == true) return

        val padding = (24 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(padding, padding * 2, padding, padding)

            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.about_title)
                textSize = 24f
                setTextColor(0xFF000000.toInt())
            })
            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.about_body)
                textSize = 16f
                setTextColor(0xFF444444.toInt())
                setPadding(0, padding, 0, padding)
            })
        }

        aboutDialog = android.app.Dialog(this, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen).apply {
            setContentView(
                content,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
            )
            // Tapping outside does nothing (it's full-screen anyway), but the Close button and the
            // back button both dismiss it — the person is never locked in.
            setCanceledOnTouchOutside(false)
            setCancelable(true)
            show()
        }
    }

    override fun onResume() {
        super.onResume()
        // Already registered (stored device token): resolve the real pairing status instead of
        // sitting in a default state. Only does work once per ViewModel lifetime.
        viewModel.refreshOnLaunch()
        // Re-check on every resume (rather than caching a value) so the toggle reflects the
        // service's true state even if the OS killed the process while the app was backgrounded.
        renderRemoteControlToggle()
    }

    override fun onDestroy() {
        activityScope.coroutineContext[Job]?.cancel()
        aboutDialog?.dismiss()
        aboutDialog = null
        super.onDestroy()
    }

    private fun onRemoteControlToggleClicked() {
        if (RemoteControlPreference.isEnabled(this)) {
            RemoteControlPreference.setEnabled(this, false)
            // If a recording is in progress right now, stop it, upload what was captured, and
            // (via RecordingManager's onRecordingStateChanged callback) stop the service and its
            // notification. A no-op when nothing is recording.
            CommandExecutorHolder.onRemoteControlDisarmed(STOP_REASON_REMOTE_CONTROL_DISABLED)
            renderRemoteControlToggle()
            return
        }

        if (canArmRemoteControl()) {
            RemoteControlPreference.setEnabled(this, true)
            renderRemoteControlToggle()
        } else if (!hasRecordAudioPermission() || !hasPostNotificationsPermission()) {
            requestRemoteControlPermissions.launch(requiredRuntimePermissions())
        } else {
            // Permissions are granted but notifications are switched off for the app or the
            // "Remote control" channel is blocked: explain, and offer the settings button.
            renderRemoteControlToggle()
        }
    }

    /**
     * Remote control may only be armed if the microphone permission is granted AND the
     * mandatory notification will actually be visible (POST_NOTIFICATIONS on API 33+, app
     * notifications enabled, "Remote control" channel not blocked).
     */
    private fun canArmRemoteControl(): Boolean =
        hasRecordAudioPermission() && RemoteControlNotificationGate.notificationsVisible(this)

    private fun requiredRuntimePermissions(): Array<String> {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions.toTypedArray()
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    // POST_NOTIFICATIONS doesn't exist as a runtime permission before API 33, where notifications
    // are always allowed by default; only API 33+ requires (and can deny) it.
    private fun hasPostNotificationsPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    private fun renderRemoteControlToggle() {
        val enabled = RemoteControlPreference.isEnabled(this)
        val notificationsVisible = RemoteControlNotificationGate.notificationsVisible(this)
        remoteControlToggleButton.text = getString(
            if (enabled) R.string.remote_control_toggle_disable else R.string.remote_control_toggle_enable
        )
        remoteControlStatusText.text = when {
            !enabled && !hasRecordAudioPermission() ->
                getString(R.string.remote_control_permission_required)
            !notificationsVisible -> getString(R.string.remote_control_notifications_hidden)
            else -> ""
        }
        notificationSettingsButton.visibility = if (notificationsVisible) View.GONE else View.VISIBLE
    }

    private fun buildLayout(): View {
        val padding = (24 * resources.displayMetrics.density).toInt()

        statusText = TextView(this).apply {
            text = getString(R.string.pairing_state_unregistered)
        }
        registerButton = Button(this).apply {
            text = "Register device"
        }
        startPairingButton = Button(this).apply {
            text = "Start pairing"
            isEnabled = false
        }
        remoteControlStatusText = TextView(this)
        notificationSettingsButton = Button(this).apply {
            text = getString(R.string.remote_control_open_notification_settings)
            visibility = View.GONE
        }
        remoteControlToggleButton = Button(this).apply {
            text = getString(R.string.remote_control_toggle_enable)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(padding, padding, padding, padding)
            addView(statusText)
            addView(registerButton)
            addView(startPairingButton)
            addView(remoteControlStatusText)
            addView(notificationSettingsButton)
            addView(remoteControlToggleButton)
        }
    }

    private fun render(state: PairingUiState) {
        when (state) {
            is PairingUiState.Unregistered -> {
                statusText.text = getString(R.string.pairing_state_unregistered)
                registerButton.isEnabled = true
                startPairingButton.isEnabled = false
            }
            is PairingUiState.Registered -> {
                statusText.text = getString(R.string.pairing_state_registered)
                registerButton.isEnabled = false
                startPairingButton.isEnabled = true
            }
            is PairingUiState.AwaitingClaim -> {
                statusText.text = getString(R.string.pairing_state_awaiting_claim, state.code)
                registerButton.isEnabled = false
                startPairingButton.isEnabled = false
            }
            is PairingUiState.Paired -> {
                statusText.text = getString(R.string.pairing_state_paired, state.controllerDeviceId)
                registerButton.isEnabled = false
                startPairingButton.isEnabled = false
            }
            is PairingUiState.Error -> {
                statusText.text = getString(R.string.pairing_state_error, state.message)
                // Never offer re-registration to an already-registered device: that would mint
                // a new device identity and orphan its pairing.
                registerButton.isEnabled = !viewModel.isRegistered
                startPairingButton.isEnabled = viewModel.isRegistered
            }
        }
    }

}
