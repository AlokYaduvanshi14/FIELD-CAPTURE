package com.fieldcapture.core.quality

import com.fieldcapture.core.glasses.LumaFrame
import com.fieldcapture.core.voice.CaptureKind
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic images with known defects. These check that each metric moves the right way and that
 * clear-cut cases get the right verdict; the real thresholds are fitted on real photos.
 */
class QualityEngineTest {
  private val w = 720
  private val h = 960

  /** Mid-grey background with a "nameplate": a light plate covered in dark glyph-like blocks. */
  private fun nameplate(x0: Int = 160, y0: Int = 280, pw: Int = 400, ph: Int = 400, bg: Int = 110, seed: Int = 1): ByteArray {
    val rnd = Random(seed)
    val img = ByteArray(w * h) { bg.toByte() }
    for (y in y0 until (y0 + ph).coerceAtMost(h)) for (x in x0 until (x0 + pw).coerceAtMost(w)) img[y * w + x] = 210.toByte()
    // rows of "characters"
    var y = y0 + 20
    while (y < y0 + ph - 30 && y < h - 30) {
      var x = x0 + 15
      while (x < x0 + pw - 20 && x < w - 20) {
        if (rnd.nextFloat() < 0.75f) {
          for (dy in 0 until 18) for (dx in 0 until 10) if (rnd.nextFloat() < 0.6f) img[(y + dy) * w + x + dx] = 30.toByte()
        }
        x += 14
      }
      y += 34
    }
    return img
  }

  private fun frame(bytes: ByteArray) = LumaFrame(w, h, bytes, 0)

  private fun boxBlur(src: ByteArray, r: Int): ByteArray {
    val tmp = IntArray(w * h)
    val out = ByteArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
      var s = 0
      var c = 0
      for (dx in -r..r) {
        val xx = (x + dx).coerceIn(0, w - 1)
        s += src[y * w + xx].toInt() and 0xFF
        c++
      }
      tmp[y * w + x] = s / c
    }
    for (y in 0 until h) for (x in 0 until w) {
      var s = 0
      var c = 0
      for (dy in -r..r) {
        val yy = (y + dy).coerceIn(0, h - 1)
        s += tmp[yy * w + x]
        c++
      }
      out[y * w + x] = (s / c).toByte()
    }
    return out
  }

  private fun scale(src: ByteArray, f: Double) = ByteArray(src.size) { ((src[it].toInt() and 0xFF) * f).toInt().coerceIn(0, 255).toByte() }

  private fun assess(bytes: ByteArray, kind: CaptureKind = CaptureKind.NAMEPLATE) =
      QualityEvaluator.assess(QualityMetrics.of(frame(bytes)), kind)

  @Test
  fun sharpNameplatePasses() {
    val v = assess(nameplate())
    assertTrue("issues ${v.issues}, metrics ${v.metrics}", v.passed)
  }

  @Test
  fun blurLowersSharpnessMonotonically() {
    val sharp = QualityMetrics.of(frame(nameplate())).sharpness
    val mild = QualityMetrics.of(frame(boxBlur(nameplate(), 2))).sharpness
    val heavy = QualityMetrics.of(frame(boxBlur(nameplate(), 6))).sharpness
    assertTrue("$sharp > $mild > $heavy", sharp > mild && mild > heavy)
  }

  @Test
  fun heavilyBlurredNameplateIsBlurry() {
    val v = assess(boxBlur(nameplate(), 6))
    assertEquals(QualityIssue.BLURRY, v.primary)
    assertTrue("motion blur is worth an automatic retry", QualityEvaluator.worthAutoRetry(v))
  }

  @Test
  fun darkImageReportsOnlyDarkness() {
    val v = assess(scale(nameplate(), 0.15))
    assertEquals(listOf(QualityIssue.TOO_DARK), v.issues)
    assertTrue("darkness needs the technician, not a retry", !QualityEvaluator.worthAutoRetry(v))
  }

  @Test
  fun glareIsFlaggedForNameplatesButNotWalls() {
    val img = nameplate()
    for (y in 300 until 520) for (x in 200 until 560) img[y * w + x] = 255.toByte()
    assertTrue(QualityIssue.GLARE in assess(img, CaptureKind.NAMEPLATE).issues)
    assertTrue(QualityIssue.GLARE !in assess(img, CaptureKind.DAMAGE).issues)
  }

  @Test
  fun flatFrameHasNoDetail() {
    val v = assess(ByteArray(w * h) { 128.toByte() }, CaptureKind.DAMAGE)
    assertEquals(QualityIssue.NO_DETAIL, v.primary)
  }

  @Test
  fun nameplateRunningOffTheEdgeIsCutOff() {
    // Plate extends past the left and top edges.
    val v = assess(nameplate(x0 = 0, y0 = 0, pw = 330, ph = 520))
    assertTrue("issues ${v.issues}, ratio ${v.metrics.borderEnergyRatio}", QualityIssue.CUT_OFF in v.issues || QualityIssue.OFF_CENTER in v.issues)
  }

  @Test
  fun centredPlateHasLowBorderEnergy() {
    val centred = QualityMetrics.of(frame(nameplate())).borderEnergyRatio
    val cut = QualityMetrics.of(frame(nameplate(x0 = 0, y0 = 0, pw = 330, ph = 520))).borderEnergyRatio
    assertTrue("$centred < $cut", centred < cut)
  }

  @Test
  fun metricsAreScaleInvariantEnoughAcrossResolutions() {
    // Same scene at half resolution should land on the same side of the threshold.
    val big = QualityMetrics.of(frame(nameplate()))
    val half = QualityMetrics.downscale(frame(nameplate()), 480)
    val small = QualityMetrics.of(half)
    assertEquals(big.meanLuma, small.meanLuma, 3.0)
    assertTrue(QualityEvaluator.assess(small, CaptureKind.NAMEPLATE).passed)
  }

  @Test
  fun motionDetectsShiftedFrames() {
    val a = frame(nameplate())
    val shifted = ByteArray(w * h).also { out ->
      val src = nameplate()
      for (y in 0 until h) for (x in 0 until w) out[y * w + x] = src[y * w + (x + 40).coerceAtMost(w - 1)]
    }
    assertEquals(0.0, QualityMetrics.motion(a, a), 0.001)
    assertTrue(QualityMetrics.motion(a, frame(shifted)) > QualityThresholds().maxMotion)
  }

  @Test
  fun bestAttemptPrefersFewerIssuesThenSharper() {
    val blurry = assess(boxBlur(nameplate(), 6))
    val sharp = assess(nameplate())
    assertEquals(1, QualityEvaluator.best(listOf(blurry, sharp)))
  }

  @Test
  fun thresholdsJsonOverridesOnlyGivenKeys() {
    val t = ThresholdsJson.parse("""{"minSharpness": 123.5, "maxGlareFraction": 0.02, "source": "fitted on 48 frames"}""")
    assertEquals(123.5, t.minSharpness, 0.0)
    assertEquals(0.02, t.maxGlareFraction, 0.0)
    assertEquals(QualityThresholds().minMeanLuma, t.minMeanLuma, 0.0)
    assertEquals("fitted on 48 frames", t.source)
  }
}
