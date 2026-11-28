package com.fieldcapture.glasses

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.fieldcapture.core.glasses.CapturedPhoto
import com.fieldcapture.core.glasses.LumaFrame
import com.fieldcapture.core.glasses.PhotoSource
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.VideoFrame
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

internal object FrameConversion {
  /**
   * Copies the Y plane out of a raw DAT frame. DAT doesn't document which YUV 4:2:0 layout it
   * uses, but all of them begin with width*height luma bytes, which is all we need.
   */
  fun lumaOf(frame: VideoFrame): LumaFrame? {
    val size = frame.width * frame.height
    val buffer = frame.buffer.duplicate()
    if (buffer.remaining() < size) buffer.rewind()
    if (buffer.remaining() < size) return null
    val luma = ByteArray(size)
    buffer.get(luma)
    return LumaFrame(frame.width, frame.height, luma, frame.presentationTimeUs)
  }
}

internal object PhotoConversion {
  /** Long side used for on-device quality checks, so metrics are comparable across sources. */
  const val QUALITY_LONG_SIDE = 1280
  private const val JPEG_QUALITY = 90

  fun toCapturedPhoto(photo: PhotoData): CapturedPhoto {
    val bitmap =
        when (photo) {
          is PhotoData.Bitmap -> photo.bitmap
          is PhotoData.HEIC -> decodeHeic(photo)
        }
    val jpeg = ByteArrayOutputStream().use { out ->
      bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
      out.toByteArray()
    }
    return CapturedPhoto(
        jpeg = jpeg,
        width = bitmap.width,
        height = bitmap.height,
        luma = lumaOf(bitmap, QUALITY_LONG_SIDE),
        source = PhotoSource.GLASSES_PHOTO,
    )
  }

  /** Rec.601 luma of [bitmap], downscaled so its long side is at most [maxLongSide]. */
  fun lumaOf(bitmap: Bitmap, maxLongSide: Int): LumaFrame {
    val scale = maxLongSide.toFloat() / maxOf(bitmap.width, bitmap.height)
    val scaled =
        if (scale < 1f) {
          Bitmap.createScaledBitmap(
              bitmap,
              (bitmap.width * scale).toInt().coerceAtLeast(1),
              (bitmap.height * scale).toInt().coerceAtLeast(1),
              true,
          )
        } else {
          bitmap
        }
    val pixels = IntArray(scaled.width * scaled.height)
    scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
    val luma = ByteArray(pixels.size)
    for (i in pixels.indices) {
      val p = pixels[i]
      val r = (p shr 16) and 0xFF
      val g = (p shr 8) and 0xFF
      val b = p and 0xFF
      luma[i] = ((77 * r + 150 * g + 29 * b) shr 8).toByte()
    }
    return LumaFrame(scaled.width, scaled.height, luma, timestampUs = 0)
  }

  // Glasses HEIC stills carry orientation in EXIF, which BitmapFactory ignores for HEIC.
  private fun decodeHeic(photo: PhotoData.HEIC): Bitmap {
    val buffer = photo.data.duplicate().apply { rewind() }
    val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
    val decoded =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw GlassesException("Could not decode HEIC photo (${bytes.size} bytes)")
    val orientation =
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    val degrees =
        when (orientation) {
          ExifInterface.ORIENTATION_ROTATE_90 -> 90f
          ExifInterface.ORIENTATION_ROTATE_180 -> 180f
          ExifInterface.ORIENTATION_ROTATE_270 -> 270f
          else -> return decoded
        }
    val matrix = Matrix().apply { postRotate(degrees) }
    return Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
  }
}
