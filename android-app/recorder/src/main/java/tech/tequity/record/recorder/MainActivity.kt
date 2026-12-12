package tech.tequity.record.recorder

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import tech.tequity.record.common.network.ApiClient
import tech.tequity.record.recorder.onboarding.OnboardingActivity
import tech.tequity.record.recorder.pairing.AndroidTokenStore
import tech.tequity.record.recorder.pairing.PairingUiState
import tech.tequity.record.recorder.pairing.PairingViewModel
import tech.tequity.record.recorder.service.RemoteControlForegroundService

/**
 * Entry point screen for the recorder device: lets the user register the device and pair it
 * with a controller, rendering each [PairingUiState] as it changes, and lets the user grant the
 * microphone permission and toggle the remote-control foreground service on/off.
 *
 * TODO(task-8): base URL and DI wiring will be finalized when the app is fully wired together;
 * [BACKEND_BASE_URL] is a placeholder until then.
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

    // Requests RECORD_AUDIO (required on all supported API levels) together with
    // POST_NOTIFICATIONS on API 33+ (required there for ANY notification, including a
    // foreground-service one, to actually display) — both are asked for up front, before the
    // service is started, since without POST_NOTIFICATIONS the mandatory "remote control enabled"
    // notification could otherwise silently fail to show.
    private val requestRemoteControlPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            if (hasRecordAudioPermission()) {
                RemoteControlForegroundService.start(this)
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

        val tokenStore = AndroidTokenStore(applicationContext)
        val api = ApiClient.create(BACKEND_BASE_URL) { tokenStore.get() }
        viewModel = PairingViewModel(api, tokenStore)

        setContentView(buildLayout())

        registerButton.setOnClickListener { viewModel.register() }
        startPairingButton.setOnClickListener { viewModel.startPairing() }
        remoteControlToggleButton.setOnClickListener { onRemoteControlToggleClicked() }

        activityScope.launch {
            viewModel.state.collect { state -> render(state) }
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-check on every resume (rather than caching a value) so the toggle reflects the
        // service's true state even if the OS killed the process while the app was backgrounded.
        renderRemoteControlToggle()
    }

    override fun onDestroy() {
        activityScope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    private fun onRemoteControlToggleClicked() {
        if (RemoteControlForegroundService.isRunning(this)) {
            RemoteControlForegroundService.stop(this)
            renderRemoteControlToggle()
            return
        }

        if (hasRecordAudioPermission() && hasPostNotificationsPermission()) {
            RemoteControlForegroundService.start(this)
            renderRemoteControlToggle()
        } else {
            requestRemoteControlPermissions.launch(requiredRuntimePermissions())
        }
    }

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
        val running = RemoteControlForegroundService.isRunning(this)
        remoteControlToggleButton.text = getString(
            if (running) R.string.remote_control_toggle_disable else R.string.remote_control_toggle_enable
        )
        remoteControlStatusText.text = when {
            running && !hasPostNotificationsPermission() ->
                getString(R.string.remote_control_notifications_permission_warning)
            !running && (!hasRecordAudioPermission() || !hasPostNotificationsPermission()) ->
                getString(R.string.remote_control_permission_required)
            else -> ""
        }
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
                registerButton.isEnabled = true
                startPairingButton.isEnabled = true
            }
        }
    }

    companion object {
        private const val BACKEND_BASE_URL = "https://record.tequity.tech/"
    }
}
