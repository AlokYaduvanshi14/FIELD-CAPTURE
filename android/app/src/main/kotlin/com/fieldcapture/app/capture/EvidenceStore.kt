package com.fieldcapture.app.capture

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** A JPEG safely on disk, with the hash the server uses to detect duplicates and tampering. */
data class StoredImage(val path: String, val sha256: String, val bytes: Int)

/**
 * Writes evidence images to app-private storage. Each write goes to a temp file, is fsynced, then
 * renamed, so a crash or a dead battery mid-write never leaves a truncated JPEG that the database
 * points at.
 */
class EvidenceStore(private val root: File) {
  fun save(walkthroughId: String, captureId: String, jpeg: ByteArray): StoredImage {
    val dir = File(root, walkthroughId).apply { mkdirs() }
    val target = File(dir, "$captureId.jpg")
    val temp = File(dir, "$captureId.jpg.tmp")
    FileOutputStream(temp).use { out ->
      out.write(jpeg)
      out.fd.sync()
    }
    check(temp.renameTo(target)) { "Could not move ${temp.name} into place" }
    return StoredImage(target.absolutePath, sha256(jpeg), jpeg.size)
  }

  companion object {
    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
  }
}
