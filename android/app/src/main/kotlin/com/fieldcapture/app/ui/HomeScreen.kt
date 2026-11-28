package com.fieldcapture.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fieldcapture.app.data.WalkthroughSummary
import com.fieldcapture.app.session.WalkthroughService
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.session.WalkPhase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Job dashboard: start a walk-through, get back to an open one, see recent ones. */
@Composable
fun HomeScreen(
    viewModel: SessionViewModel,
    onStartWalkthrough: () -> Unit,
    onOpenSession: () -> Unit,
    onOpenJob: (String) -> Unit,
    syncStatus: @Composable () -> Unit,
) {
  val walk by viewModel.walk.collectAsStateWithLifecycle()
  val availability by viewModel.availability.collectAsStateWithLifecycle()
  val recent by viewModel.recent.collectAsStateWithLifecycle()

  LazyColumn(
      Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    item {
      Text("FieldCapture", style = MaterialTheme.typography.headlineMedium)
      Text(
          when (val a = availability) {
            is DeviceAvailability.Connected -> "${a.name} connected"
            is DeviceAvailability.Disconnected -> "${a.name} disconnected"
            DeviceAvailability.NoDevice -> "No glasses paired. Pair them on the Device tab."
          },
          style = MaterialTheme.typography.bodyMedium,
      )
      syncStatus()
    }
    item {
      if (walk.isOpen) {
        Card(
            Modifier.fillMaxWidth().clickable(onClick = onOpenSession),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        ) {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (walk.phase == WalkPhase.SUSPENDED) "Unfinished walk-through" else "Walk-through in progress",
                style = MaterialTheme.typography.titleMedium,
            )
            StatusPill(WalkthroughService.label(walk), StatusColors.of(walk.phase))
            BigButton("Open session", onOpenSession)
          }
        }
      } else {
        BigButton(
            "Start walk-through",
            onStartWalkthrough,
            enabled = availability is DeviceAvailability.Connected,
        )
      }
    }
    item { Text("Recent walk-throughs", style = MaterialTheme.typography.titleMedium) }
    if (recent.isEmpty()) item { Text("None yet.", style = MaterialTheme.typography.bodyMedium) }
    items(recent, key = { it.id }) { WalkthroughRow(it) { onOpenJob(it.jobId) } }
  }
}

@Composable
private fun WalkthroughRow(item: WalkthroughSummary, onClick: () -> Unit) {
  val time = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
  Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text(item.title, style = MaterialTheme.typography.titleSmall)
        Text(
            "Started ${time.format(Date(item.startedAt))}" +
                (item.endedAt?.let { " · ${(it - item.startedAt) / 60_000} min" } ?: "") +
                " · ${item.disconnects} disconnect" + (if (item.disconnects == 1) "" else "s"),
            style = MaterialTheme.typography.bodySmall,
        )
      }
      Text(if (item.phase == "STOPPED") "Record ›" else item.phase, style = MaterialTheme.typography.labelMedium)
    }
  }
}
