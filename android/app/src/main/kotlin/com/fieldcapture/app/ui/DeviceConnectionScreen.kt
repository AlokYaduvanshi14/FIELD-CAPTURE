package com.fieldcapture.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.glasses.SessionPhase

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeviceConnectionScreen(
    viewModel: DeviceViewModel,
    onRegister: () -> Unit,
) {
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  val preview by viewModel.preview.collectAsStateWithLifecycle()
  val phase = state.session.phase

  Column(
      modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("Device connection", style = MaterialTheme.typography.headlineSmall)

    Card(Modifier.fillMaxWidth()) {
      Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StatusRow("Mode", if (state.useMock) "Mock Device Kit" else "Real glasses", null)
        StatusRow("Registration", state.registration.name, state.registration.name == "REGISTERED")
        StatusRow("Glasses", availabilityLabel(state.availability), state.availability is DeviceAvailability.Connected)
        StatusRow(
            "Session",
            phase.name + (state.session.stopReason?.let { " · $it" } ?: ""),
            when (phase) {
              SessionPhase.STREAMING -> true
              SessionPhase.STOPPED -> false
              else -> null
            },
        )
      }
    }

    if (state.useMock) {
      Text("Mock glasses", style = MaterialTheme.typography.titleMedium)
      val mock = viewModel.mock()
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = viewModel::pairMockGlasses) { Text(if (state.mock.paired) "Re-wear" else "Pair + wear") }
        OutlinedButton(onClick = mock::powerOff, enabled = state.mock.paired) { Text("Power off") }
        OutlinedButton(onClick = mock::powerOn, enabled = state.mock.paired) { Text("Power on") }
        OutlinedButton(onClick = mock::fold, enabled = state.mock.paired) { Text("Fold") }
        OutlinedButton(onClick = mock::unfold, enabled = state.mock.paired) { Text("Unfold") }
        OutlinedButton(onClick = mock::doff, enabled = state.mock.paired) { Text("Doff") }
        OutlinedButton(onClick = mock::don, enabled = state.mock.paired) { Text("Don") }
        OutlinedButton(onClick = mock::tap, enabled = state.mock.paired) { Text("Tap") }
        OutlinedButton(onClick = mock::tapAndHold, enabled = state.mock.paired) { Text("Tap + hold") }
      }
      state.mock.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    } else {
      OutlinedButton(onClick = onRegister) { Text("Connect via Meta AI app") }
    }

    Text("Type a voice command", style = MaterialTheme.typography.titleMedium)
    var typed by rememberSaveable { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically) {
      androidx.compose.material3.OutlinedTextField(
          value = typed,
          onValueChange = { typed = it },
          modifier = Modifier.weight(1f),
          singleLine = true,
          placeholder = { Text("capture damage kitchen north wall") },
      )
      Spacer(Modifier.width(8.dp))
      Button(onClick = { viewModel.typeCommand(typed); typed = "" }, enabled = typed.isNotBlank()) { Text("Send") }
    }

    Text("Camera check", style = MaterialTheme.typography.titleMedium)
    Text(
        "Start a walk-through on the Session tab, then take a test photo here.",
        style = MaterialTheme.typography.bodySmall,
    )
    Button(onClick = viewModel::capturePhoto, enabled = phase == SessionPhase.STREAMING && !state.isCapturing) {
      Text(if (state.isCapturing) "Capturing…" else "Capture test photo")
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Frame("Live stream (luma)", Modifier.weight(1f)) {
        preview?.let {
          Image(it.asImageBitmap(), "Live glasses stream", Modifier.fillMaxWidth(), contentScale = ContentScale.Fit)
        }
      }
      Frame("Last photo", Modifier.weight(1f)) {
        state.lastPhoto?.let {
          Image(it.bitmap.asImageBitmap(), "Last captured photo", Modifier.fillMaxWidth(), contentScale = ContentScale.Fit)
        }
      }
    }
    state.lastPhoto?.let {
      Text("Photo ${it.width}×${it.height}, ${it.jpegBytes / 1024} KB, ${it.latencyMs} ms", style = MaterialTheme.typography.bodySmall)
    }

    Text("Event log", style = MaterialTheme.typography.titleMedium)
    state.log.forEach { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
  }
}

@Composable
private fun StatusRow(label: String, value: String, ok: Boolean?) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Box(
        Modifier.size(10.dp)
            .background(
                when (ok) {
                  true -> Color(0xFF2E7D32)
                  false -> Color(0xFFC62828)
                  null -> Color(0xFF9E9E9E)
                },
                CircleShape,
            ),
    )
    Spacer(Modifier.width(8.dp))
    Text("$label: ", style = MaterialTheme.typography.bodyMedium)
    Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
  }
}

@Composable
private fun Frame(title: String, modifier: Modifier, content: @Composable () -> Unit) {
  Column(modifier) {
    Text(title, style = MaterialTheme.typography.labelMedium)
    Box(Modifier.fillMaxWidth().aspectRatio(9f / 16f).background(Color(0xFF202020)), contentAlignment = Alignment.Center) {
      content()
    }
  }
}

private fun availabilityLabel(availability: DeviceAvailability): String =
    when (availability) {
      DeviceAvailability.NoDevice -> "none paired"
      is DeviceAvailability.Disconnected -> "${availability.name} · disconnected"
      is DeviceAvailability.Connected ->
          "${availability.name} · connected" +
              (availability.batteryPercent?.let { " · $it%" } ?: "") +
              when (availability.isDonned) {
                true -> " · worn"
                false -> " · not worn"
                null -> ""
              }
    }
