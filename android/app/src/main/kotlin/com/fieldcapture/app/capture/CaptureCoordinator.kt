package com.fieldcapture.app.capture

import android.util.Log
import com.fieldcapture.app.data.CaptureDao
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.session.Announcer
import com.fieldcapture.app.session.WalkthroughController
import com.fieldcapture.core.glasses.GlassesDevice
import com.fieldcapture.core.voice.CaptureKind
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where a capture came from: the spoken words that triggered it. */
data class CaptureTrigger(val transcript: String?, val asrConfidence: Float?, val commandAt: Long)

/**
 * Turns a capture decision into evidence on disk and a row in the database, then tells the
 * technician it worked. Photos and notes are saved locally first, always; upload comes later and
 * separately (Phase 8), so nothing here waits on the network.
 *
 * Phase 5 inserts the on-device quality gate between the photo and the save.
 */
class CaptureCoordinator(
    private val glasses: GlassesDevice,
    private val walkthrough: WalkthroughController,
    private val dao: CaptureDao,
    private val store: EvidenceStore,
    private val announcer: Announcer,
    private val clock: () -> Long = System::currentTimeMillis,
) {
  private val photoLock = Mutex()

  private val _busy = MutableStateFlow(false)
  val busy: StateFlow<Boolean> = _busy.asStateFlow()

  suspend fun lastRoom(): String? {
    val ids = walkthrough.ids.value ?: return null
    return withContext(Dispatchers.IO) { dao.lastRoom(ids.walkthroughId) }
  }

  suspend fun capturePhoto(kind: CaptureKind, room: String?, surface: String?, roomInferred: Boolean, trigger: CaptureTrigger, replaces: CaptureEntity? = null) {
    val ids = walkthrough.ids.value ?: return
    if (!photoLock.tryLock()) {
      announcer.say("Still saving the last photo.")
      return
    }
    _busy.value = true
    try {
      val photo = glasses.capturePhoto().getOrElse { error ->
        Log.w(TAG, "capturePhoto failed", error)
        announcer.say("Photo failed. Say ${if (kind == CaptureKind.NAMEPLATE) "capture nameplate" else "capture damage"} again.")
        return
      }
      val captureId = UUID.randomUUID().toString()
      val entity =
          withContext(Dispatchers.IO) {
            val image = store.save(ids.walkthroughId, captureId, photo.jpeg)
            CaptureEntity(
                id = captureId,
                walkthroughId = ids.walkthroughId,
                jobId = ids.jobId,
                type = kind.name,
                capturedAt = clock(),
                transcript = trigger.transcript,
                asrConfidence = trigger.asrConfidence,
                room = room,
                roomInferred = roomInferred,
                surface = surface,
                noteText = null,
                imagePath = image.path,
                imageSha256 = image.sha256,
                imageWidth = photo.width,
                imageHeight = photo.height,
                imageSource = photo.source.name,
                retakeCount = (replaces?.retakeCount ?: -1) + 1,
                commandAt = trigger.commandAt,
            ).also { capture ->
              dao.insert(capture)
              replaces?.let { dao.markSuperseded(it.id, capture.id) }
            }
          }
      Log.i(TAG, "Saved ${entity.type} ${entity.id} (${photo.width}x${photo.height}) in ${entity.capturedAt - trigger.commandAt} ms")
      announcer.say(confirmation(kind, room, surface, roomInferred))
    } finally {
      _busy.value = false
      photoLock.unlock()
    }
  }

  /** Retakes the most recent photo with the same kind and location. The old one is kept. */
  suspend fun retakeLast(trigger: CaptureTrigger) {
    val ids = walkthrough.ids.value ?: return
    val last = withContext(Dispatchers.IO) { dao.lastPhoto(ids.walkthroughId) }
    if (last == null) {
      announcer.say("Nothing to retake yet.")
      return
    }
    capturePhoto(CaptureKind.valueOf(last.type), last.room, last.surface, last.roomInferred, trigger, replaces = last)
  }

  suspend fun saveNote(text: String, room: String?, roomInferred: Boolean, trigger: CaptureTrigger) {
    val ids = walkthrough.ids.value ?: return
    withContext(Dispatchers.IO) {
      dao.insert(
          CaptureEntity(
              id = UUID.randomUUID().toString(),
              walkthroughId = ids.walkthroughId,
              jobId = ids.jobId,
              type = CaptureKind.NOTE.name,
              capturedAt = clock(),
              transcript = trigger.transcript,
              asrConfidence = trigger.asrConfidence,
              room = room,
              roomInferred = roomInferred,
              surface = null,
              noteText = text,
              imagePath = null,
              imageSha256 = null,
              imageWidth = null,
              imageHeight = null,
              imageSource = null,
              commandAt = trigger.commandAt,
          ),
      )
    }
    announcer.say("Note saved.")
  }

  private fun confirmation(kind: CaptureKind, room: String?, surface: String?, roomInferred: Boolean): String =
      when (kind) {
        CaptureKind.NAMEPLATE -> "Nameplate captured."
        CaptureKind.DAMAGE -> {
          val where = listOfNotNull(room, surface).joinToString(", ")
          when {
            where.isEmpty() -> "Damage captured. No room or surface given."
            room == null -> "Damage captured: $where. No room given."
            roomInferred -> "Damage captured: ${surface ?: "no surface given"}, still in $room."
            else -> "Damage captured: $where."
          }
        }
        CaptureKind.NOTE -> "Note saved."
      }

  private companion object {
    const val TAG = "FieldCapture:Capture"
  }
}
