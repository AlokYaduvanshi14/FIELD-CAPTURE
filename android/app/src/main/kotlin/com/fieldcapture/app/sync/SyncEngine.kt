package com.fieldcapture.app.sync

import android.util.Log
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.data.FieldCaptureDatabase
import com.fieldcapture.app.data.OutboxEntity
import com.fieldcapture.core.sync.SyncDecision
import com.fieldcapture.core.sync.SyncPolicy
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Something that can run a sync pass soon (WorkManager in the app, direct calls in tests). */
fun interface SyncKicker {
  fun kick()
}

/**
 * Offline-first upload queue.
 *
 * - Enqueue happens in the same moment the local data is saved, so a capture is "in the queue"
 *   from the instant it exists on the phone.
 * - Items are sent in dependency order: the job (session + journal), then captures, then the final
 *   "finalize" once every capture is acknowledged.
 * - Every upload is idempotent on the server (capture id + sha256), so retrying after a lost
 *   response can't create duplicates.
 * - Attempts and next-attempt times live in Room, so a retry schedule survives process death,
 *   reboots and days without signal.
 */
class SyncEngine(
    private val db: FieldCaptureDatabase,
    private val client: BackendClient,
    private val recordsDir: File,
    private val device: () -> DeviceInfoPayload,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = { Random.nextDouble() },
) {
  private val outbox = db.outboxDao()
  private val json = Json { encodeDefaults = true; explicitNulls = true }
  private val mutex = Mutex()
  var kicker: SyncKicker = SyncKicker {}

  data class Report(val attempted: Int, val done: Int, val retried: Int, val failed: Int, val lastError: String?)

  private val _lastReport = MutableStateFlow<Report?>(null)
  val lastReport: StateFlow<Report?> = _lastReport.asStateFlow()

  private val _running = MutableStateFlow(false)
  val running: StateFlow<Boolean> = _running.asStateFlow()

  // --- enqueue --------------------------------------------------------------------------------

  suspend fun onJobChanged(jobId: String) = withContext(Dispatchers.IO) {
    val id = "job:$jobId"
    outbox.enqueue(OutboxEntity(id, "JOB", jobId, jobId, "PENDING", createdAt = clock()))
    outbox.reopen(id) // journal/session changed: send the latest version (server upserts)
    kicker.kick()
  }

  suspend fun onCaptureSaved(capture: CaptureEntity, superseded: String?) = withContext(Dispatchers.IO) {
    outbox.enqueue(OutboxEntity("capture:${capture.id}", "CAPTURE", capture.id, capture.jobId, "PENDING", createdAt = clock()))
    // The replaced capture's metadata changed (superseded_by): resend it so the record knows.
    superseded?.let { outbox.reopen("capture:$it") }
    kicker.kick()
  }

  suspend fun onWalkthroughEnded(jobId: String) = withContext(Dispatchers.IO) {
    onJobChanged(jobId)
    outbox.enqueue(OutboxEntity("finalize:$jobId", "FINALIZE", jobId, jobId, "PENDING", createdAt = clock() + 1))
    kicker.kick()
  }

  // --- run ------------------------------------------------------------------------------------

  /** One pass over everything due. Stops early when the server is unreachable. */
  suspend fun runOnce(): Report =
      mutex.withLock {
        withContext(Dispatchers.IO) {
          _running.value = true
          var attempted = 0
          var done = 0
          var retried = 0
          var failed = 0
          var lastError: String? = null
          try {
            pass@ while (true) {
              val due = outbox.due(clock(), 25)
              if (due.isEmpty()) break
              for (item in due) {
                attempted++
                val (decision, result) = send(item)
                when (decision) {
                  SyncDecision.Done -> {
                    done++
                    outbox.markDone(item.id, clock(), result?.elapsedMs, result?.bytesSent)
                    if (item.kind == "FINALIZE") refreshRecord(item.jobId)
                  }
                  is SyncDecision.Retry -> {
                    retried++
                    lastError = decision.reason
                    val next = clock() + if (decision.reason == WAITING) WAIT_FOR_CAPTURES_MS else SyncPolicy.backoffMs(item.attempts + 1, random())
                    outbox.markRetry(item.id, next, decision.reason)
                    // No connection: everything else would fail the same way. Stop the pass.
                    if (result?.code == null && decision.reason != WAITING && decision.reason != LOCAL_MISSING) break@pass
                  }
                  is SyncDecision.Fail -> {
                    failed++
                    lastError = decision.reason
                    outbox.markFailed(item.id, decision.reason)
                    Log.e(TAG, "Upload rejected permanently: ${item.id}: ${decision.reason}")
                  }
                }
              }
            }
          } finally {
            _running.value = false
          }
          Report(attempted, done, retried, failed, lastError).also {
            _lastReport.value = it
            if (attempted > 0) Log.i(TAG, "Sync pass: $it")
          }
        }
      }

  suspend fun nextDueAt(): Long? = withContext(Dispatchers.IO) { outbox.nextDueAt() }

  private suspend fun send(item: OutboxEntity): Pair<SyncDecision, HttpResult?> {
    return when (item.kind) {
        "JOB" -> {
          val payload = buildJob(item.jobId) ?: return SyncDecision.Retry(LOCAL_MISSING) to null
          val r = client.putJob(item.jobId, json.encodeToString(payload))
          SyncPolicy.classify(r.code, r.body, r.ioError) to r
        }
        "CAPTURE" -> {
          val capture = db.captureDao().byId(item.refId) ?: return SyncDecision.Retry(LOCAL_MISSING) to null
          val file = capture.imagePath?.let(::File)
          if (file != null && !file.exists()) return SyncDecision.Fail("evidence file missing on phone: ${file.path}") to null
          val r = client.putCapture(capture.id, json.encodeToString(capture.toPayload()), file)
          SyncPolicy.classify(r.code, r.body, r.ioError) to r
        }
        "FINALIZE" -> {
          if (outbox.pendingCaptures(item.jobId) > 0) return SyncDecision.Retry(WAITING) to null
          val r = client.finalize(item.jobId)
          SyncPolicy.classify(r.code, r.body, r.ioError) to r
        }
        else -> SyncDecision.Fail("unknown outbox kind ${item.kind}") to null
      }
  }

  private suspend fun buildJob(jobId: String): JobPayload? {
    val sessions = db.sessionDao()
    val job = sessions.job(jobId) ?: return null
    val walkthroughs = sessions.walkthroughsForJob(jobId).map { it to sessions.events(it.id) }
    return jobPayload(job, walkthroughs, device())
  }

  // --- job record cache -----------------------------------------------------------------------

  /** Fetches the latest job record and caches it, so the record screens work offline. */
  suspend fun refreshRecord(jobId: String): String? =
      withContext(Dispatchers.IO) {
        val r = client.getRecord(jobId)
        if (r.code == 200 && r.body != null) {
          recordsDir.mkdirs()
          val target = File(recordsDir, "$jobId.json")
          val tmp = File(recordsDir, "$jobId.json.tmp")
          tmp.writeText(r.body)
          tmp.renameTo(target)
          r.body
        } else {
          Log.w(TAG, "Record fetch for $jobId failed: ${r.code ?: r.ioError}")
          null
        }
      }

  fun cachedRecord(jobId: String): String? = File(recordsDir, "$jobId.json").takeIf { it.exists() }?.readText()

  private companion object {
    const val TAG = "FieldCapture:Sync"
    const val WAITING = "waiting for captures to upload"
    const val LOCAL_MISSING = "local row not written yet"
    const val WAIT_FOR_CAPTURES_MS = 3_000L
  }
}
