package com.fieldcapture.core.quality

import com.fieldcapture.core.voice.CaptureKind

enum class QualityIssue(val spoken: String) {
  BLURRY("Image is blurry. Hold the camera steady."),
  TOO_DARK("Lighting is insufficient. Move closer to a light source."),
  GLARE("Too much glare. Tilt your head slightly to move the reflection."),
  NO_DETAIL("Nothing in focus to read. Move closer to the object."),
  CUT_OFF("Object is not properly framed. Step back so all of it is in view."),
  OFF_CENTER("Object is off to the side. Look straight at it."),
}

data class QualityVerdict(val metrics: QualityMetrics, val issues: List<QualityIssue>) {
  val passed: Boolean
    get() = issues.isEmpty()

  /** The one thing to fix first, in order of how badly it ruins extraction. */
  val primary: QualityIssue?
    get() = issues.minByOrNull { it.ordinal }
}

/**
 * Thresholds. Defaults are provisional, chosen from the synthetic unit tests and first principles,
 * and they are **replaced by values fitted on the labelled dataset** by `eval/calibrate_quality.py`
 * (written to `config/quality_thresholds.json`, bundled into the app). See docs/eval_report.md for
 * how they were derived and the false-retake rate they produce.
 */
data class QualityThresholds(
    val minSharpness: Double = 60.0,
    val minMeanLuma: Double = 45.0,
    val maxDarkFraction: Double = 0.55,
    val maxGlareFraction: Double = 0.08,
    val minContrast: Double = 18.0,
    val minEdgeDensity: Double = 4.0,
    /** Nameplates only: text runs off the frame. */
    val maxBorderEnergyRatio: Double = 1.6,
    val maxCentroidOffset: Double = 0.45,
    /** Live gate: mean abs luma change between frames (0–255) above which the camera is moving. */
    val maxMotion: Double = 6.0,
    val source: String = "provisional defaults",
)

object QualityEvaluator {
  fun assess(metrics: QualityMetrics, kind: CaptureKind, t: QualityThresholds = QualityThresholds()): QualityVerdict {
    val issues = mutableListOf<QualityIssue>()
    val dark = metrics.meanLuma < t.minMeanLuma || metrics.darkFraction > t.maxDarkFraction
    if (dark) issues += QualityIssue.TOO_DARK
    // Glare matters for nameplates (stamped metal, glossy stickers); on walls a bright window
    // in frame is normal and shouldn't block a damage photo.
    if (kind == CaptureKind.NAMEPLATE && metrics.glareFraction > t.maxGlareFraction) issues += QualityIssue.GLARE
    // A dark frame always looks "blurry" and detail-free; report darkness alone so the fix is clear.
    if (!dark) {
      // Flat scene (fog, blank wall at arm's length, lens covered) vs. a real scene out of focus:
      // blur keeps global contrast but kills fine detail, so contrast separates the two.
      if (metrics.contrast < t.minContrast) issues += QualityIssue.NO_DETAIL
      else if (metrics.sharpness < t.minSharpness) issues += QualityIssue.BLURRY
    }
    if (kind == CaptureKind.NAMEPLATE && QualityIssue.NO_DETAIL !in issues && !dark) {
      if (metrics.borderEnergyRatio > t.maxBorderEnergyRatio) issues += QualityIssue.CUT_OFF
      else if (metrics.centroidOffset > t.maxCentroidOffset) issues += QualityIssue.OFF_CENTER
    }
    return QualityVerdict(metrics, issues)
  }

  /**
   * Retrying straight away only helps when the problem is motion. Darkness, glare and framing need
   * the technician to do something, so prompt them instead of silently re-shooting.
   */
  fun worthAutoRetry(verdict: QualityVerdict): Boolean = verdict.issues == listOf(QualityIssue.BLURRY)

  /** Among attempts, keep the one with fewest issues, then the sharpest. */
  fun best(verdicts: List<QualityVerdict>): Int =
      verdicts.indices.minWith(compareBy<Int>({ verdicts[it].issues.size }, { -verdicts[it].metrics.sharpness }))
}
