package com.fieldcapture.app.capture

import android.util.Log
import com.fieldcapture.app.data.CaptureDao
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.session.Announcer
import com.fieldcapture.app.session.WalkthroughController
import com.fieldcapture.core.glasses.CapturedPhoto
import com.fieldcapture.core.glasses.GlassesDevice
import com.fieldcapture.core.glasses.LumaFrame
import com.fieldcapture.core.quality.QualityEvaluator
import com.fieldcapture.core.quality.QualityMetrics
import com.fieldcapture.core.quality.QualityThresholds
import com.fieldcapture.core.quality.QualityVerdict
import com.fieldcapture.core.voice.CaptureKind
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Where a capture came from: the spoken words that triggered it. */
data class CaptureTrigger(val transcript: String?, val asrConfidence: Float?, val commandAt: Long)

/** Emitted after every photo capture, for the session screen and tests. */
data class CaptureOutcome(val captureId: String, val kind: CaptureKind, val verdict: QualityVerdict, val attempts: Int, val steadyWaitMs: Long)

/**
 * Turns a capture decision into evidence on disk and a row in the database, then tells the
 * technician how it went. Nothing waits on the network: upload is a separate queue.
 *
 * Quality gate, in order:
 * 1. Hold-steady gate on live stream frames (camera motion), up to [STEADY_WAIT_MS].
 * 2. Take the photo and score it with the on-device [QualityEvaluator].
 * 3. If the only problem is blur, retake automatically (up to [MAX_ATTEMPTS]); darkness, glare and
 *    framing need the technician, so they get a spoken instruction instead of a silent retry.
 * 4. Keep the best attempt. A photo that still fails is saved anyway, flagged RETAKE_SUGGESTED:
 *    evidence is never thrown away, and "retake" replaces it.
 */
class CaptureCoordinator(
    private val glasses: GlassesDevice,
    private val walkthrough: WalkthroughController,
    private val dao: CaptureDao,
    private val store: EvidenceStore,
    private val announcer: Announcer,
    private val thresholds: () -> QualityThresholds = { QualityThresholds() },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called once the capture row is committed (and the file is on disk): hand-off to sync. */
    private val onSaved: suspend (capture: CaptureEntity, superseded: String?) -> Unit = { _, _ -> },
) {
  private val photoLock = Mutex()

  private val _busy = MutableStateFlow(false)
  val busy: StateFlow<Boolean> = _busy.asStateFlow()

  private val _outcomes = MutableSharedFlow<CaptureOutcome>(extraBufferCapacity = 8)
  val outcomes: SharedFlow<CaptureOutcome> = _outcomes.asSharedFlow()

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
      val t = thresholds()
      val attempts = mutableListOf<Pair<CapturedPhoto, QualityVerdict>>()
      var steadyWaitMs = 0L
      while (attempts.size < MAX_ATTEMPTS) {
        steadyWaitMs += awaitSteady(t.maxMotion)
        val photo = glasses.capturePhoto().getOrElse { error ->
          Log.w(TAG, "capturePhoto failed (attempt ${attempts.size + 1})", error)
          null
        } ?: break
        val verdict = withContext(Dispatchers.Default) { QualityEvaluator.assess(QualityMetrics.of(photo.luma), kind, t) }
        Log.i(TAG, "Attempt ${attempts.size + 1}: ${verdict.issues.ifEmpty { listOf("PASS") }} ${verdict.metrics}")
        attempts += photo to verdict
        if (verdict.passed || !QualityEvaluator.worthAutoRetry(verdict)) break
      }
      if (attempts.isEmpty()) {
        announcer.say("Photo failed. Say ${if (kind == CaptureKind.NAMEPLATE) "capture nameplate" else "capture damage"} again.")
        return
      }
      val (photo, verdict) = attempts[QualityEvaluator.best(attempts.map { it.second })]
      val captureId = UUID.randomUUID().toString()
      val m = verdict.metrics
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
                blurScore = m.sharpness,
                meanLuma = m.meanLuma,
                darkFraction = m.darkFraction,
                glareFraction = m.glareFraction,
                qualityVerdict = if (verdict.passed) "PASS" else "RETAKE_SUGGESTED",
                qualityReasons = verdict.issues.joinToString(",") { it.name }.ifEmpty { null },
                retakeCount = (replaces?.retakeCount ?: -1) + 1,
                captureAttempts = attempts.size,
                commandAt = trigger.commandAt,
            ).also { capture ->
              dao.insert(capture)
              replaces?.let { dao.markSuperseded(it.id, capture.id) }
              onSaved(capture, replaces?.id)
            }
          }
      Log.i(TAG, "Saved ${entity.type} ${entity.id} ${entity.qualityVerdict} after ${attempts.size} attempt(s) in ${entity.capturedAt - trigger.commandAt} ms")
      _outcomes.tryEmit(CaptureOutcome(captureId, kind, verdict, attempts.size, steadyWaitMs))
      announcer.say(
          if (verdict.passed) confirmation(kind, room, surface, roomInferred)
          else "${verdict.primary!!.spoken} Saved, but say retake for a better one.",
      )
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
      val note =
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
          )
      dao.insert(note)
      onSaved(note, null)
    }
    announcer.say("Note saved.")
  }

  /**
   * Waits until two consecutive stream frames differ by less than [maxMotion], or gives up after
   * [STEADY_WAIT_MS] (a tech on a ladder can't always hold still; a slightly soft photo beats none).
   * Returns how long it waited.
   */
  private suspend fun awaitSteady(maxMotion: Double): Long {
    val started = clock()
    var previous: LumaFrame? = null
    withTimeoutOrNull(STEADY_WAIT_MS) {
      glasses.frames.first { frame ->
        val steady = previous?.let { QualityMetrics.motion(it, frame) < maxMotion } ?: false
        previous = frame
        steady
      }
    }
    return clock() - started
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

  companion object {
    private const val TAG = "FieldCapture:Capture"
    const val MAX_ATTEMPTS = 3
    const val STEADY_WAIT_MS = 1_500L
  }
}
