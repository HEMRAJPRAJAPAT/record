package tech.tequity.record.controller

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import okhttp3.HttpUrl.Companion.toHttpUrl
import tech.tequity.record.common.network.ApiClient
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.controller.commands.CommandSender
import tech.tequity.record.controller.devicestatus.DeviceStatusUiState
import tech.tequity.record.controller.devicestatus.DeviceStatusViewModel
import tech.tequity.record.controller.history.RecordingHistoryContent
import tech.tequity.record.controller.history.RecordingHistoryViewModel
import tech.tequity.record.controller.pairing.AndroidTokenStore
import tech.tequity.record.controller.pairing.ControllerPairingUiState
import tech.tequity.record.controller.pairing.ControllerPairingViewModel
import tech.tequity.record.controller.ws.StatusSocketClient

private const val ROUTE_PAIRING = "pairing"
private const val ROUTE_STATUS = "status"
private const val ROUTE_HISTORY = "history"

class MainActivity : ComponentActivity() {

    private val tokenStore by lazy { AndroidTokenStore(applicationContext) }

    private val api: ApiService by lazy {
        ApiClient.create(BuildConfig.BACKEND_BASE_URL) { tokenStore.get() }
    }

    private val pairingViewModel: ControllerPairingViewModel by viewModels {
        viewModelFactory {
            initializer {
                ControllerPairingViewModel(api = api, tokenStore = tokenStore)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ControllerApp(
                        pairingViewModel = pairingViewModel,
                        api = api,
                        tokenStore = { tokenStore.get() }
                    )
                }
            }
        }
    }
}

/** Builds the WebSocket URL (`<base>/ws`) that [StatusSocketClient] connects to from the plain http(s) backend base URL. */
internal fun buildWsUrl(baseUrl: String): String =
    baseUrl.toHttpUrl().newBuilder().addPathSegment("ws").build().toString()

@Composable
fun ControllerApp(
    pairingViewModel: ControllerPairingViewModel,
    api: ApiService,
    tokenStore: () -> String?
) {
    val navController = rememberNavController()
    val pairingState by pairingViewModel.state.collectAsState()

    // Once pairing succeeds, move on to the status screen; the pairing screen is popped off the
    // back stack so the back button doesn't return the user to a stale pairing flow.
    LaunchedEffect(pairingState) {
        // This effect re-fires after rotation (activity recreation) while still Paired, when the
        // restored back stack is already past the pairing screen: only navigate away from pairing
        // itself, and never stack a second status entry on top of an existing one.
        if (pairingState is ControllerPairingUiState.Paired &&
            navController.currentDestination?.route == ROUTE_PAIRING
        ) {
            navController.navigate(ROUTE_STATUS) {
                popUpTo(ROUTE_PAIRING) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    NavHost(navController = navController, startDestination = ROUTE_PAIRING) {
        composable(ROUTE_PAIRING) {
            ControllerPairingScreen(
                state = pairingState,
                onRegister = pairingViewModel::register,
                onClaim = pairingViewModel::claim
            )
        }

        composable(ROUTE_STATUS) {
            // The view model is recreated whenever this destination's composition is (rotation,
            // returning from history, process death), so the id of the command being shown is
            // saved per back-stack entry and handed back; the view model re-fetches its state.
            var savedLastCommandId by rememberSaveable { mutableStateOf<String?>(null) }
            val deviceStatusViewModel = remember {
                DeviceStatusViewModel(
                    socket = StatusSocketClient(buildWsUrl(BuildConfig.BACKEND_BASE_URL), tokenStore),
                    sender = CommandSender(api),
                    api = api,
                    initialLastCommandId = savedLastCommandId
                )
            }
            DisposableEffect(Unit) {
                onDispose { deviceStatusViewModel.close() }
            }
            val uiState by deviceStatusViewModel.uiState.collectAsState()
            LaunchedEffect(uiState.lastCommandId) { savedLastCommandId = uiState.lastCommandId }
            DeviceStatusScreen(
                uiState = uiState,
                onStart = deviceStatusViewModel::sendStart,
                onStop = deviceStatusViewModel::sendStop,
                onNavigateToHistory = { navController.navigate(ROUTE_HISTORY) }
            )
        }

        composable(ROUTE_HISTORY) {
            val historyViewModel = remember { RecordingHistoryViewModel(api) }
            LaunchedEffect(Unit) { historyViewModel.refresh() }
            val uiState by historyViewModel.uiState.collectAsState()
            RecordingHistoryContent(uiState)
        }
    }
}

@Composable
fun ControllerPairingScreen(
    state: ControllerPairingUiState,
    onRegister: () -> Unit,
    onClaim: (String) -> Unit
) {
    var code by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        when (state) {
            is ControllerPairingUiState.Unregistered -> {
                Text("This device is not registered yet.")
                Button(onClick = onRegister) {
                    Text("Register device")
                }
            }

            is ControllerPairingUiState.CheckingPairing -> {
                Text("Checking pairing status...")
            }

            is ControllerPairingUiState.Registered, is ControllerPairingUiState.Claiming -> {
                Text("Enter the pairing code shown on the recorder device.")
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text("Pairing code") },
                    enabled = state !is ControllerPairingUiState.Claiming,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = { onClaim(code) },
                    enabled = state !is ControllerPairingUiState.Claiming && code.isNotBlank()
                ) {
                    Text(if (state is ControllerPairingUiState.Claiming) "Pairing..." else "Pair")
                }
            }

            is ControllerPairingUiState.Paired -> {
                Text("Paired with recorder device: ${state.recorderDeviceId}")
            }

            is ControllerPairingUiState.Error -> {
                if (state.fromRegistration) {
                    Text("This device is not registered yet.")
                    Button(onClick = onRegister) {
                        Text("Register device")
                    }
                } else {
                    Text("Enter the pairing code shown on the recorder device.")
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it },
                        label = { Text("Pairing code") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = { onClaim(code) }, enabled = code.isNotBlank()) {
                        Text("Pair")
                    }
                }
                Text("Error: ${state.message}")
            }
        }
    }
}

@Composable
fun DeviceStatusScreen(
    uiState: DeviceStatusUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onNavigateToHistory: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            when (uiState.recorderOnline) {
                true -> "Recorder: online"
                false -> "Recorder: offline"
                null -> "Recorder: status unknown"
            }
        )

        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Button(onClick = onStart) {
                Text("Start recording")
            }
            Button(onClick = onStop) {
                Text("Stop recording")
            }
        }

        uiState.lastCommandState?.let { commandState ->
            Text("Last command state: $commandState")
        }

        uiState.lastError?.let { error ->
            Text("Error: $error", color = MaterialTheme.colorScheme.error)
        }

        uiState.connectionError?.let { error ->
            Text(error, color = MaterialTheme.colorScheme.error)
        }

        Button(onClick = onNavigateToHistory) {
            Text("View recording history")
        }
    }
}
