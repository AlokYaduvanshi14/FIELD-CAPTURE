package com.fieldcapture.core.quality

import com.fieldcapture.core.glasses.LumaFrame
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Measurements of one image, computed on luma only. All metrics run on the image scaled to
 * [ANALYSIS_LONG_SIDE] px, so a threshold means the same thing whatever the source resolution
 * (glasses stream 504×896, glasses photo, phone photo): blur scores are scale dependent.
 *
 * The same code runs on the phone and in `quality-cli` on a laptop. Thresholds are fitted on the
 * dataset with exactly what ships.
 */
data class QualityMetrics(
    /** Variance of the 3×3 Laplacian. Low = blurry. Computed on the central 60% of the frame. */
    val sharpness: Double,
    /** Mean luma, 0–255. */
    val meanLuma: Double,
    /** Fraction of pixels with luma < 30 (crushed shadows). */
    val darkFraction: Double,
    /** Fraction of pixels with luma >= 250 (clipped highlights: glare on metal nameplates). */
    val glareFraction: Double,
    /** Standard deviation of luma. Very low = flat/foggy image, nothing readable. */
    val contrast: Double,
    /** Mean gradient magnitude over the whole frame: how much detail there is at all. */
    val edgeDensity: Double,
    /**
     * Gradient energy per pixel in the outer border band divided by that in the whole frame.
     * Well above 1 means detail is piled against the edges: the subject runs off the frame.
     */
    val borderEnergyRatio: Double,
    /** Distance of the gradient-energy centroid from the centre, as a fraction of half-diagonal. */
    val centroidOffset: Double,
    val width: Int,
    val height: Int,
) {
  companion object {
    const val ANALYSIS_LONG_SIDE = 640
    private const val BORDER_FRACTION = 0.08
    private const val CENTER_FRACTION = 0.6

    fun of(frame: LumaFrame): QualityMetrics {
      val img = downscale(frame, ANALYSIS_LONG_SIDE)
      val w = img.width
      val h = img.height
      val y = img.luma

      var sum = 0.0
      var sumSq = 0.0
      var dark = 0
      var glare = 0
      for (b in y) {
        val v = b.toInt() and 0xFF
        sum += v
        sumSq += v.toDouble() * v
        if (v < 30) dark++
        if (v >= 250) glare++
      }
      val n = (w * h).toDouble()
      val mean = sum / n
      val contrast = sqrt(max(0.0, sumSq / n - mean * mean))

      // Laplacian variance on the central region (where the subject is when framed well).
      val cx0 = (w * (1 - CENTER_FRACTION) / 2).toInt().coerceAtLeast(1)
      val cy0 = (h * (1 - CENTER_FRACTION) / 2).toInt().coerceAtLeast(1)
      val cx1 = (w - cx0).coerceAtMost(w - 1)
      val cy1 = (h - cy0).coerceAtMost(h - 1)
      var lSum = 0.0
      var lSq = 0.0
      var lCount = 0
      for (row in cy0 until cy1) {
        val o = row * w
        for (col in cx0 until cx1) {
          val c = y[o + col].toInt() and 0xFF
          val lap =
              (y[o + col - 1].toInt() and 0xFF) + (y[o + col + 1].toInt() and 0xFF) +
                  (y[o - w + col].toInt() and 0xFF) + (y[o + w + col].toInt() and 0xFF) - 4 * c
          lSum += lap
          lSq += lap.toDouble() * lap
          lCount++
        }
      }
      val lMean = if (lCount > 0) lSum / lCount else 0.0
      val sharpness = if (lCount > 0) lSq / lCount - lMean * lMean else 0.0

      // Gradient energy: total, border band, centroid.
      val bx = max(1, (w * BORDER_FRACTION).toInt())
      val by = max(1, (h * BORDER_FRACTION).toInt())
      var gTotal = 0.0
      var gBorder = 0.0
      var borderPixels = 0
      var gx = 0.0
      var gy = 0.0
      var pixels = 0
      for (row in 1 until h - 1) {
        val o = row * w
        for (col in 1 until w - 1) {
          val dx = (y[o + col + 1].toInt() and 0xFF) - (y[o + col - 1].toInt() and 0xFF)
          val dy = (y[o + w + col].toInt() and 0xFF) - (y[o - w + col].toInt() and 0xFF)
          val g = hypot(dx.toDouble(), dy.toDouble())
          gTotal += g
          gx += g * col
          gy += g * row
          pixels++
          if (col < bx || col >= w - bx || row < by || row >= h - by) {
            gBorder += g
            borderPixels++
          }
        }
      }
      val edgeDensity = if (pixels > 0) gTotal / pixels else 0.0
      val borderRatio =
          if (gTotal > 0 && borderPixels > 0) (gBorder / borderPixels) / (gTotal / pixels) else 0.0
      val centroidOffset =
          if (gTotal > 0) {
            val dxc = gx / gTotal - w / 2.0
            val dyc = gy / gTotal - h / 2.0
            hypot(dxc, dyc) / hypot(w / 2.0, h / 2.0)
          } else 0.0

      return QualityMetrics(
          sharpness = sharpness,
          meanLuma = mean,
          darkFraction = dark / n,
          glareFraction = glare / n,
          contrast = contrast,
          edgeDensity = edgeDensity,
          borderEnergyRatio = borderRatio,
          centroidOffset = centroidOffset,
          width = frame.width,
          height = frame.height,
      )
    }

    /** Box-filter downscale so the long side is at most [longSide]. */
    fun downscale(frame: LumaFrame, longSide: Int): LumaFrame {
      val scale = longSide.toDouble() / max(frame.width, frame.height)
      if (scale >= 1.0) return frame
      val w = max(1, (frame.width * scale).toInt())
      val h = max(1, (frame.height * scale).toInt())
      val out = ByteArray(w * h)
      val sx = frame.width.toDouble() / w
      val sy = frame.height.toDouble() / h
      for (row in 0 until h) {
        val y0 = (row * sy).toInt()
        val y1 = max(y0 + 1, ((row + 1) * sy).toInt()).coerceAtMost(frame.height)
        for (col in 0 until w) {
          val x0 = (col * sx).toInt()
          val x1 = max(x0 + 1, ((col + 1) * sx).toInt()).coerceAtMost(frame.width)
          var s = 0
          var c = 0
          for (yy in y0 until y1) {
            val o = yy * frame.width
            for (xx in x0 until x1) {
              s += frame.luma[o + xx].toInt() and 0xFF
              c++
            }
          }
          out[row * w + col] = (s / c).toByte()
        }
      }
      return LumaFrame(w, h, out, frame.timestampUs)
    }

    /**
     * Mean absolute luma difference between two frames at 64 px long side: a cheap camera-motion
     * signal for the live "hold steady" gate before taking a photo.
     */
    fun motion(a: LumaFrame, b: LumaFrame): Double {
      val sa = downscale(a, 64)
      val sb = downscale(b, 64)
      if (sa.width != sb.width || sa.height != sb.height) return Double.MAX_VALUE
      var d = 0L
      for (i in sa.luma.indices) d += abs((sa.luma[i].toInt() and 0xFF) - (sb.luma[i].toInt() and 0xFF))
      return d.toDouble() / sa.luma.size
    }
  }
}
