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
import com.fieldcapture.app.session.WalkthroughService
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
