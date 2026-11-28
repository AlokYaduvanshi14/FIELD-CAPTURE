package com.fieldcapture.qualitycli

import com.fieldcapture.core.glasses.LumaFrame
import com.fieldcapture.core.quality.QualityEvaluator
import com.fieldcapture.core.quality.QualityMetrics
import com.fieldcapture.core.quality.QualityThresholds
import com.fieldcapture.core.quality.ThresholdsJson
import com.fieldcapture.core.voice.CaptureKind
import java.io.File
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * quality-cli <images dir> <out.csv> [thresholds.json]
 *
 * Writes one row of on-device quality metrics per image (jpg/jpeg/png), plus the verdict the app
 * would give with the given thresholds, for both capture kinds.
 */
fun main(args: Array<String>) {
  if (args.size < 2) {
    System.err.println("usage: quality-cli <images dir> <out.csv> [thresholds.json]")
    exitProcess(2)
  }
  val dir = File(args[0])
  val out = File(args[1])
  val thresholds = args.getOrNull(2)?.let { ThresholdsJson.parse(File(it).readText()) } ?: QualityThresholds()
  val images =
      dir.walkTopDown()
          .filter { it.isFile && it.extension.lowercase() in setOf("jpg", "jpeg", "png") }
          .sortedBy { it.relativeTo(dir).path }
          .toList()
  if (images.isEmpty()) {
    System.err.println("No images under ${dir.absolutePath}")
    exitProcess(1)
  }
  out.parentFile?.mkdirs()
  out.printWriter().use { w ->
    w.println(
        "file,width,height,sharpness,mean_luma,dark_fraction,glare_fraction,contrast,edge_density," +
            "border_energy_ratio,centroid_offset,issues_nameplate,issues_damage,ms",
    )
    for (file in images) {
      val image = ImageIO.read(file)
      if (image == null) {
        System.err.println("skip (unreadable): ${file.name}")
        continue
      }
      val started = System.nanoTime()
      val luma = ByteArray(image.width * image.height)
      // Same Rec.601 integer weights as the app's photo conversion.
      for (y in 0 until image.height) for (x in 0 until image.width) {
        val p = image.getRGB(x, y)
        luma[y * image.width + x] = ((77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8).toByte()
      }
      val m = QualityMetrics.of(LumaFrame(image.width, image.height, luma, 0))
      val ms = (System.nanoTime() - started) / 1_000_000
      val np = QualityEvaluator.assess(m, CaptureKind.NAMEPLATE, thresholds).issues.joinToString("|") { it.name }
      val dmg = QualityEvaluator.assess(m, CaptureKind.DAMAGE, thresholds).issues.joinToString("|") { it.name }
      w.println(
          listOf(
                  file.relativeTo(dir).path, m.width, m.height, "%.2f".format(m.sharpness), "%.2f".format(m.meanLuma),
                  "%.4f".format(m.darkFraction), "%.4f".format(m.glareFraction), "%.2f".format(m.contrast),
                  "%.3f".format(m.edgeDensity), "%.3f".format(m.borderEnergyRatio), "%.3f".format(m.centroidOffset),
                  np, dmg, ms,
              )
              .joinToString(","),
      )
    }
  }
  println("Wrote ${images.size} rows to ${out.path} (thresholds: ${thresholds.source})")
}
