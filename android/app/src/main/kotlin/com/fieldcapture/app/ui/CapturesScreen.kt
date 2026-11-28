package com.fieldcapture.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.data.OutboxEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Capture history: every photo and note, its on-device quality verdict, and whether it has uploaded. */
@Composable
fun CapturesScreen(viewModel: InsightsViewModel) {
  val captures by viewModel.captures.collectAsStateWithLifecycle()
  val sync by viewModel.captureSync.collectAsStateWithLifecycle()
  val online by viewModel.online.collectAsStateWithLifecycle()
  val counts by viewModel.counts.collectAsStateWithLifecycle()

  LazyColumn(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    item {
      Text("Capture history", style = MaterialTheme.typography.headlineSmall)
      SyncPill(online, counts?.pending ?: 0, counts?.failed ?: 0)
    }
    if (captures.isEmpty()) item { Text("No captures yet. Say \"capture nameplate\" during a walk-through.") }
    items(captures, key = { it.id }) { CaptureCard(it, sync[it.id], viewModel) }
  }
}

@Composable
fun SyncPill(online: Boolean, pending: Int, failed: Int) {
  val (text, color) =
      when {
        failed > 0 -> "$failed upload(s) rejected · see Diagnostics" to StatusColors.Error
        !online && pending > 0 -> "Offline · $pending waiting to upload" to StatusColors.Warn
        !online -> "Offline · everything is saved on the phone" to StatusColors.Warn
        pending > 0 -> "Uploading · $pending pending" to StatusColors.Busy
        else -> "All synced" to StatusColors.Ok
      }
  StatusPill(text, color)
}

@Composable
private fun CaptureCard(capture: CaptureEntity, sync: OutboxEntity?, viewModel: InsightsViewModel) {
  var thumb by remember(capture.id) { mutableStateOf<Bitmap?>(null) }
  LaunchedEffect(capture.imagePath) { capture.imagePath?.let { thumb = viewModel.thumbnail(it) } }
  val time = SimpleDateFormat("MMM d HH:mm:ss", Locale.getDefault())
  Card(Modifier.fillMaxWidth()) {
    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.size(72.dp).background(Color(0xFF303030), RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
        thumb?.let { Image(it.asImageBitmap(), null, Modifier.size(72.dp), contentScale = ContentScale.Crop) }
            ?: Text(if (capture.type == "NOTE") "NOTE" else "…", color = Color.White, style = MaterialTheme.typography.labelSmall)
      }
      Spacer(Modifier.width(10.dp))
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val where = listOfNotNull(capture.room?.let { if (capture.roomInferred) "$it (inferred)" else it }, capture.surface).joinToString(" · ")
        Text(
            when (capture.type) {
              "NOTE" -> "Note: ${capture.noteText}"
              "NAMEPLATE" -> "Nameplate"
              else -> "Damage"
            } + if (where.isNotEmpty()) " · $where" else "",
            style = MaterialTheme.typography.titleSmall,
        )
        Text(time.format(Date(capture.capturedAt)) + " · “${capture.transcript ?: ""}”", style = MaterialTheme.typography.bodySmall)
        if (capture.type != "NOTE") {
          val q = capture.qualityVerdict ?: "unchecked"
          Text(
              "Quality: $q" + (capture.qualityReasons?.let { " ($it)" } ?: "") +
                  " · sharpness ${capture.blurScore?.let { "%.0f".format(it) } ?: "–"}, luma ${capture.meanLuma?.let { "%.0f".format(it) } ?: "–"}" +
                  (if (capture.captureAttempts > 1) " · ${capture.captureAttempts} shots" else ""),
              color = if (q == "PASS") StatusColors.Ok else StatusColors.Warn,
              style = MaterialTheme.typography.bodySmall,
          )
        }
        if (capture.supersededBy != null) Text("Replaced by a retake (kept as evidence)", style = MaterialTheme.typography.bodySmall)
        Text(
            when (sync?.state) {
              "DONE" -> "Uploaded" + (sync.uploadMs?.let { " in $it ms" } ?: "")
              "FAILED" -> "Upload rejected: ${sync.lastError}"
              "PENDING" -> "Waiting to upload" + if (sync.attempts > 0) " (try ${sync.attempts + 1}: ${sync.lastError})" else ""
              else -> "Saved on phone"
            },
            color = when (sync?.state) {
              "DONE" -> StatusColors.Ok
              "FAILED" -> StatusColors.Error
              else -> StatusColors.Idle
            },
            style = MaterialTheme.typography.bodySmall,
        )
      }
    }
  }
}
