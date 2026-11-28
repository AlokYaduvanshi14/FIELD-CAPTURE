package com.fieldcapture.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Evaluation / diagnostics: back-office connection, upload queue, voice recognition stats and the
 * quality thresholds in use. For the developer and the back office, not the technician.
 */
@Composable
fun DiagnosticsScreen(viewModel: InsightsViewModel) {
  val counts by viewModel.counts.collectAsStateWithLifecycle()
  val online by viewModel.online.collectAsStateWithLifecycle()
  val running by viewModel.syncRunning.collectAsStateWithLifecycle()
  val report by viewModel.lastReport.collectAsStateWithLifecycle()
  val outbox by viewModel.outbox.collectAsStateWithLifecycle()
  val speech by viewModel.speechStats.collectAsStateWithLifecycle()
  val ignored by viewModel.ignoredUtterances.collectAsStateWithLifecycle()
  val voice by viewModel.voiceEvents.collectAsStateWithLifecycle()
  val backend by viewModel.backendStatus.collectAsStateWithLifecycle()
  var url by rememberSaveable { mutableStateOf(viewModel.backendUrl) }
  var token by rememberSaveable { mutableStateOf(viewModel.backendToken) }
  val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

  Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Text("Diagnostics", style = MaterialTheme.typography.headlineSmall)

    Section("Back office") {
      OutlinedTextField(url, { url = it }, label = { Text("URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
      OutlinedTextField(token, { token = it }, label = { Text("Token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
          viewModel.backendUrl = url
          viewModel.backendToken = token
          viewModel.testBackend()
        }) { Text("Save & test") }
        OutlinedButton(onClick = viewModel::syncNow) { Text(if (running) "Syncing…" else "Sync now") }
      }
      backend?.let { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
      Text("Over USB: run `adb reverse tcp:8000 tcp:8000` and use http://127.0.0.1:8000", style = MaterialTheme.typography.bodySmall)
    }

    Section("Upload queue") {
      SyncPill(online, counts?.pending ?: 0, counts?.failed ?: 0)
      Text("Pending ${counts?.pending ?: 0} · uploaded ${counts?.done ?: 0} · rejected ${counts?.failed ?: 0}")
      report?.let { Text("Last pass: ${it.done}/${it.attempted} sent, ${it.retried} retry, ${it.failed} rejected" + (it.lastError?.let { e -> " · $e" } ?: ""), style = MaterialTheme.typography.bodySmall) }
      val uploads = outbox.filter { it.state == "DONE" && it.uploadMs != null && it.kind == "CAPTURE" }
      if (uploads.isNotEmpty()) {
        val avgMs = uploads.map { it.uploadMs!! }.average()
        val kb = uploads.mapNotNull { it.bytes }.average() / 1024
        Text("Capture upload: avg ${"%.0f".format(avgMs)} ms, avg ${"%.0f".format(kb)} KB (n=${uploads.size})", style = MaterialTheme.typography.bodySmall)
      }
      outbox.take(12).forEach {
        Text("${time.format(Date(it.createdAt))} ${it.kind} ${it.refId.take(8)} ${it.state}" + (if (it.attempts > 1) " ×${it.attempts}" else "") + (it.lastError?.let { e -> " · $e" } ?: ""),
             fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
      }
    }

    Section("Voice") {
      Text("Engine: ${if (speech.onDevice) "on-device (works offline)" else "default (needs signal)"}" + if (speech.offlineModelMissing) " · offline English not installed" else "")
      Text("Recognizer sessions ${speech.sessions} · results ${speech.results} · errors ${speech.errors.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { "none" }}", style = MaterialTheme.typography.bodySmall)
      val refused = voice.count { it.outcome.startsWith("said:") }
      val alt = voice.count { it.alternativeIndex > 0 }
      Text("Commands recognised ${voice.size} · not commands $ignored · refused with hint $refused · rescued by 2nd-best hypothesis $alt", style = MaterialTheme.typography.bodySmall)
      voice.take(8).forEach { Text("“${it.transcript}” → ${it.outcome}", style = MaterialTheme.typography.bodySmall) }
    }

    Section("Capture quality thresholds") {
      val t = viewModel.thresholds
      Text("Source: ${t.source}", style = MaterialTheme.typography.bodySmall)
      Text(
          "sharpness ≥ ${t.minSharpness} · mean luma ≥ ${t.minMeanLuma} · dark px ≤ ${t.maxDarkFraction} · glare px ≤ ${t.maxGlareFraction}\n" +
              "contrast ≥ ${t.minContrast} · border energy ≤ ${t.maxBorderEnergyRatio} · centroid offset ≤ ${t.maxCentroidOffset} · motion ≤ ${t.maxMotion}",
          fontFamily = FontFamily.Monospace,
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
  Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      content()
    }
  }
}
