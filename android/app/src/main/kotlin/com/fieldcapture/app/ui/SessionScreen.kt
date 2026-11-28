package com.fieldcapture.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.session.WalkthroughService
import com.fieldcapture.app.voice.Heard
import com.fieldcapture.core.voice.ListenStatus
import com.fieldcapture.core.session.WalkPhase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Active capture session. Designed to be glanced at, not operated: the big status pill and the
 * last spoken message say everything. Buttons exist for when voice isn't an option.
 */
@Composable
fun SessionScreen(viewModel: SessionViewModel, onStartWalkthrough: () -> Unit) {
  val walk by viewModel.walk.collectAsStateWithLifecycle()
  val announcement by viewModel.lastAnnouncement.collectAsStateWithLifecycle()
  val preview by viewModel.preview.collectAsStateWithLifecycle()
  val journal by viewModel.journal.collectAsStateWithLifecycle()
  val listen by viewModel.listenStatus.collectAsStateWithLifecycle()
  val heard by viewModel.lastHeard.collectAsStateWithLifecycle()
  val captures by viewModel.captures.collectAsStateWithLifecycle()
  val busy by viewModel.captureBusy.collectAsStateWithLifecycle()
  val speechStats by viewModel.speechStats.collectAsStateWithLifecycle()
  val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

  Column(
      Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    StatusPill(WalkthroughService.label(walk), StatusColors.of(walk.phase), Modifier.fillMaxWidth())
    WalkthroughService.detail(walk).takeIf { it.isNotBlank() }?.let {
      Text(it, style = MaterialTheme.typography.bodyLarge)
    }
    announcement?.let { Text("“$it”", style = MaterialTheme.typography.bodyMedium) }
    VoiceCard(listen, heard, busy)
    if (speechStats.offlineModelMissing) {
      Text(
          "Voice needs signal: offline English speech isn't installed. Settings → Google → Voice → Offline speech recognition.",
          color = StatusColors.Warn,
          style = MaterialTheme.typography.bodySmall,
      )
    }

    Box(
        Modifier.fillMaxWidth().aspectRatio(4f / 3f).background(Color(0xFF202020)),
        contentAlignment = Alignment.Center,
    ) {
      val bitmap = preview
      if (bitmap != null) {
        Image(bitmap.asImageBitmap(), "Glasses camera", Modifier.fillMaxWidth(), contentScale = ContentScale.Fit)
      } else {
        Text(
            if (walk.phase == WalkPhase.ACTIVE) "Waiting for frames…" else "Camera not streaming",
            color = Color.White,
        )
      }
    }

    when (walk.phase) {
      WalkPhase.IDLE,
      WalkPhase.STOPPED -> BigButton("Start walk-through", onStartWalkthrough)
      WalkPhase.PAUSED,
      WalkPhase.SUSPENDED ->
          ButtonRow {
            BigButton("Resume", viewModel::resume, Modifier.weight(1f), color = StatusColors.Ok)
            BigButton("End", viewModel::stop, Modifier.weight(1f), primary = false)
          }
      else ->
          ButtonRow {
            BigButton("Pause", viewModel::pause, Modifier.weight(1f), color = StatusColors.Warn)
            BigButton("End", viewModel::stop, Modifier.weight(1f), primary = false)
          }
    }

    if (captures.isNotEmpty()) {
      Text("Captures (${captures.count { it.supersededBy == null }})", style = MaterialTheme.typography.titleMedium)
      captures.take(12).forEach { CaptureRow(it, time) }
    }

    if (journal.isNotEmpty()) {
      Text("Session journal", style = MaterialTheme.typography.titleMedium)
      journal.forEach { event ->
        Text(
            "${time.format(Date(event.at))}  ${event.type}" + (event.detail?.let { " · $it" } ?: ""),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
        )
      }
    }
  }
}

@Composable
private fun VoiceCard(listen: ListenStatus, heard: Heard?, busy: Boolean) {
  androidx.compose.material3.Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      val (label, color) =
          when (listen) {
            ListenStatus.LISTENING -> "Listening" to StatusColors.Ok
            ListenStatus.HEARING -> "Hearing you…" to StatusColors.Busy
            ListenStatus.MUTED -> "Speaking" to StatusColors.Idle
            ListenStatus.RETRYING -> "Microphone retrying" to StatusColors.Warn
            ListenStatus.UNAVAILABLE -> "Voice unavailable" to StatusColors.Error
            ListenStatus.OFF -> "Microphone off" to StatusColors.Idle
          }
      StatusPill(if (busy) "Saving photo…" else label, if (busy) StatusColors.Busy else color)
      heard?.let {
        Text("Heard: “${it.text}”", style = MaterialTheme.typography.bodyMedium)
        when {
          it.partial -> Unit
          it.command == null -> Text("Not a command", style = MaterialTheme.typography.bodySmall)
          else -> Text("${it.command} → ${it.outcome}", style = MaterialTheme.typography.bodySmall)
        }
      }
    }
  }
}

@Composable
private fun CaptureRow(capture: CaptureEntity, time: SimpleDateFormat) {
  val where = listOfNotNull(capture.room?.let { if (capture.roomInferred) "$it*" else it }, capture.surface).joinToString(" · ")
  val what =
      when (capture.type) {
        "NOTE" -> "Note: ${capture.noteText}"
        "NAMEPLATE" -> "Nameplate"
        else -> "Damage"
      }
  Text(
      "${time.format(Date(capture.capturedAt))}  $what" + (if (where.isNotEmpty()) "  ($where)" else "") +
          (if (capture.supersededBy != null) "  [retaken]" else "") +
          (capture.imageWidth?.let { "  ${it}×${capture.imageHeight}" } ?: ""),
      style = MaterialTheme.typography.bodySmall,
  )
}
