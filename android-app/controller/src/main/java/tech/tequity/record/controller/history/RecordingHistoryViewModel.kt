package tech.tequity.record.controller.history

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.RecordingDto

/** UI state for the controller's recording-history screen. */
data class RecordingHistoryUiState(val items: List<RecordingDto> = emptyList(), val error: String? = null)

/**
 * Drives the controller's recording-history screen, fetching the recording list from
 * [ApiService.listRecordings].
 *
 * A failed [refresh] keeps the previously-fetched [RecordingHistoryUiState.items] intact and
 * surfaces [RecordingHistoryUiState.error] instead - the user keeps seeing their last-known
 * history rather than it disappearing because of a transient network error.
 *
 * Keeps its own [scope] rather than `viewModelScope`, matching
 * [tech.tequity.record.controller.devicestatus.DeviceStatusViewModel]'s pattern, so tests observe
 * state transitions synchronously once the fake [ApiService] call returns.
 */
class RecordingHistoryViewModel(
    private val api: ApiService,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
) {
    private val _uiState = MutableStateFlow(RecordingHistoryUiState())
    val uiState: StateFlow<RecordingHistoryUiState> = _uiState.asStateFlow()

    fun refresh() {
        scope.launch {
            try {
                val items = api.listRecordings()
                _uiState.value = _uiState.value.copy(items = items, error = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.message ?: "Failed to load recordings")
            }
        }
    }
}
