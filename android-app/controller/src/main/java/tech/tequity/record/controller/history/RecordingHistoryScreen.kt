package tech.tequity.record.controller.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tech.tequity.record.common.network.RecordingDto

/**
 * Renders the controller's recording-history list from [viewModel].uiState: each [RecordingDto]'s
 * status, duration, and stop reason, plus any fetch [RecordingHistoryUiState.error] (shown without
 * clearing whatever items are already on screen - see [RecordingHistoryViewModel]).
 */
@Composable
fun RecordingHistoryScreen(viewModel: RecordingHistoryViewModel) {
    val uiState by viewModel.uiState.collectAsState()
    RecordingHistoryContent(uiState)
}

@Composable
fun RecordingHistoryContent(uiState: RecordingHistoryUiState) {
    Column(modifier = Modifier.fillMaxSize()) {
        uiState.error?.let { error ->
            Text(
                text = error,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            )
        }

        if (uiState.items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize()) {
                Text(
                    text = "No recordings yet",
                    modifier = Modifier
                        .padding(16.dp)
                        .align(Alignment.Center)
                )
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(uiState.items) { recording ->
                    RecordingHistoryRow(recording)
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun RecordingHistoryRow(recording: RecordingDto) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(text = recording.createdAt, style = MaterialTheme.typography.titleMedium)
        Text(text = "Status: ${recording.status}", style = MaterialTheme.typography.bodyMedium)
        Text(
            text = "Duration: ${formatDuration(recording.durationSeconds)}",
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = "Stop reason: ${recording.stopReason ?: "Unknown"}",
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

private fun formatDuration(durationSeconds: Int?): String {
    if (durationSeconds == null) return "Unknown"
    val minutes = durationSeconds / 60
    val seconds = durationSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}
