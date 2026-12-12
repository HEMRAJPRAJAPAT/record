package tech.tequity.record.controller

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import tech.tequity.record.common.network.ApiClient
import tech.tequity.record.controller.pairing.AndroidTokenStore
import tech.tequity.record.controller.pairing.ControllerPairingUiState
import tech.tequity.record.controller.pairing.ControllerPairingViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: ControllerPairingViewModel by viewModels {
        viewModelFactory {
            initializer {
                val tokenStore = AndroidTokenStore(applicationContext)
                ControllerPairingViewModel(
                    api = ApiClient.create(BuildConfig.BACKEND_BASE_URL) { tokenStore.get() },
                    tokenStore = tokenStore
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val state by viewModel.state.collectAsState()
                    ControllerPairingScreen(
                        state = state,
                        onRegister = viewModel::register,
                        onClaim = viewModel::claim
                    )
                }
            }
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
