package com.fieldcapture.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fieldcapture.core.glasses.LumaFrame
import com.fieldcapture.core.session.WalkPhase

/** Status colours are fixed and high-contrast: they must read at a glance, in sunlight. */
object StatusColors {
  val Ok = Color(0xFF2E7D32)
  val Busy = Color(0xFF1565C0)
  val Warn = Color(0xFFEF6C00)
  val Error = Color(0xFFC62828)
  val Idle = Color(0xFF757575)

  fun of(phase: WalkPhase): Color =
      when (phase) {
        WalkPhase.ACTIVE -> Ok
        WalkPhase.CONNECTING -> Busy
        WalkPhase.PAUSED,
        WalkPhase.SUSPENDED -> Warn
        WalkPhase.RECONNECTING -> Error
        WalkPhase.IDLE,
        WalkPhase.STOPPED -> Idle
      }
}

@Composable
fun StatusPill(text: String, color: Color, modifier: Modifier = Modifier) {
  Row(
      modifier.background(color, RoundedCornerShape(50)).padding(horizontal = 16.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(10.dp).background(Color.White, CircleShape))
    Spacer(Modifier.width(8.dp))
    Text(text, color = Color.White, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
  }
}

/** Large touch targets: gloves, and a phone in a chest mount. */
@Composable
fun BigButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, primary: Boolean = true, color: Color? = null) {
  val mod = modifier.fillMaxWidth().heightIn(min = 64.dp)
  if (primary) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = mod,
        colors = if (color != null) ButtonDefaults.buttonColors(containerColor = color) else ButtonDefaults.buttonColors(),
    ) { Text(text, style = MaterialTheme.typography.titleMedium) }
  } else {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = mod) {
      Text(text, style = MaterialTheme.typography.titleMedium)
    }
  }
}

@Composable
fun ButtonRow(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

fun LumaFrame.toBitmap(): Bitmap {
  val pixels = IntArray(width * height)
  for (i in pixels.indices) {
    val y = luma[i].toInt() and 0xFF
    pixels[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
  }
  return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}
