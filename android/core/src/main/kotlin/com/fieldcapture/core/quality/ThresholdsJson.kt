package com.fieldcapture.core.quality

/**
 * Reads `config/quality_thresholds.json` (written by eval/calibrate_quality.py) without a JSON
 * library dependency in :core. Flat object of numbers plus a "source" string. Missing keys keep
 * their defaults, so a partial calibration file is safe.
 */
object ThresholdsJson {
  fun parse(json: String, defaults: QualityThresholds = QualityThresholds()): QualityThresholds {
    fun num(key: String): Double? =
        Regex("\"$key\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][-+]?[0-9]+)?)").find(json)?.groupValues?.get(1)?.toDouble()
    val source = Regex("\"source\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)
    return QualityThresholds(
        minSharpness = num("minSharpness") ?: defaults.minSharpness,
        minMeanLuma = num("minMeanLuma") ?: defaults.minMeanLuma,
        maxDarkFraction = num("maxDarkFraction") ?: defaults.maxDarkFraction,
        maxGlareFraction = num("maxGlareFraction") ?: defaults.maxGlareFraction,
        minContrast = num("minContrast") ?: defaults.minContrast,
        minEdgeDensity = num("minEdgeDensity") ?: defaults.minEdgeDensity,
        maxBorderEnergyRatio = num("maxBorderEnergyRatio") ?: defaults.maxBorderEnergyRatio,
        maxCentroidOffset = num("maxCentroidOffset") ?: defaults.maxCentroidOffset,
        maxMotion = num("maxMotion") ?: defaults.maxMotion,
        source = source ?: defaults.source,
    )
  }
}
