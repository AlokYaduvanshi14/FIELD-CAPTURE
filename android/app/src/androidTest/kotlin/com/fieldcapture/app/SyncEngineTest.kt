package com.fieldcapture.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fieldcapture.app.capture.EvidenceStore
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.data.FieldCaptureDatabase
import com.fieldcapture.app.data.JobEntity
import com.fieldcapture.app.data.SessionEventEntity
import com.fieldcapture.app.data.WalkthroughEntity
import com.fieldcapture.app.sync.BackendClient
import com.fieldcapture.app.sync.DeviceInfoPayload
import com.fieldcapture.app.sync.SyncEngine
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Offline queue against a scripted HTTP server: no signal, lost responses, conflicts, ordering. */
@RunWith(AndroidJUnit4::class)
class SyncEngineTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var db: FieldCaptureDatabase
  private lateinit var dir: File
  private var now = 1_764_300_000_000L
  private var baseUrl = "http://127.0.0.1:1" // nothing listens here: "no signal"
  private lateinit var engine: SyncEngine
  private val servers = mutableListOf<MockWebServer>()

  private val device = DeviceInfoPayload("Mock glasses", true, "1.1.0", "test phone", "Android", "test")

  @Before
  fun setUp(): Unit = runBlocking {
    db = FieldCaptureDatabase.inMemory(context)
    dir = File(context.cacheDir, "sync-test").apply { deleteRecursively(); mkdirs() }
    engine = SyncEngine(db, BackendClient({ baseUrl }, { "t0k" }), File(dir, "records"), { device }, clock = { now }, random = { 0.5 })
    val sessions = db.sessionDao()
    sessions.createJobWithWalkthrough(JobEntity("job-1", now, "Kitchen leak"), WalkthroughEntity("walk-1", "job-1", now, now + 60_000, "STOPPED", now))
    sessions.insertEvent(SessionEventEntity(walkthroughId = "walk-1", at = now, type = "WALK_STARTED", detail = null))
    val image = EvidenceStore(File(dir, "evidence")).save("walk-1", "cap-1", ByteArray(2048) { it.toByte() })
    db.captureDao().insert(
        CaptureEntity(
            id = "cap-1", walkthroughId = "walk-1", jobId = "job-1", type = "DAMAGE", capturedAt = now + 1_000, transcript = "capture damage kitchen north wall",
            asrConfidence = 0.9f, room = "kitchen", roomInferred = false, surface = "north wall", noteText = null, imagePath = image.path,
            imageSha256 = image.sha256, imageWidth = 720, imageHeight = 1280, imageSource = "GLASSES_PHOTO", commandAt = now + 900,
        ),
    )
    engine.onJobChanged("job-1")
    engine.onCaptureSaved(db.captureDao().byId("cap-1")!!, null)
    engine.onWalkthroughEnded("job-1")
  }

  @After
  fun tearDown() {
    servers.forEach { it.shutdown() }
    db.close()
  }

  private fun server(handler: (RecordedRequest) -> MockResponse): MockWebServer =
      MockWebServer().apply {
        dispatcher = object : Dispatcher() {
          override fun dispatch(request: RecordedRequest) = handler(request)
        }
        start()
        servers += this
        baseUrl = url("/").toString().trimEnd('/')
      }

  private fun allItems() = db.query("SELECT id, state, attempts, last_error FROM outbox", null).use { c ->
    buildMap { while (c.moveToNext()) put(c.getString(0), Triple(c.getString(1), c.getInt(2), c.getString(3))) }
  }

  @Test
  fun noSignalKeepsEverythingQueuedThenUploadsInOrderWhenBack(): Unit = runBlocking {
    val offline = engine.runOnce()
    assertEquals("stops after the first network failure", 1, offline.attempted)
    assertEquals(setOf("PENDING"), allItems().values.map { it.first }.toSet())
    assertTrue(File(dir, "evidence/walk-1/cap-1.jpg").exists())

    val requests = mutableListOf<String>()
    server { r ->
      requests += "${r.method} ${r.path}"
      when {
        r.path == "/v1/jobs/job-1/record" -> MockResponse().setBody("""{"job_id":"job-1","processing_status":"extracting"}""")
        r.method == "PUT" && r.path!!.startsWith("/v1/captures/") -> {
          val body = r.body.readUtf8()
          assertTrue("metadata part", body.contains("\"walkthrough_id\":\"walk-1\""))
          assertTrue("image part", body.contains("filename=\"cap-1.jpg\""))
          MockResponse().setResponseCode(201).setBody("""{"status":"stored"}""")
        }
        else -> MockResponse().setBody("""{"status":"ok"}""")
      }
    }
    now += 60_000 // past the backoff
    val online = engine.runOnce()
    assertEquals(3, online.done)
    assertEquals(listOf("PUT /v1/jobs/job-1", "PUT /v1/captures/cap-1", "POST /v1/jobs/job-1/finalize", "GET /v1/jobs/job-1/record"), requests)
    assertEquals(setOf("DONE"), allItems().values.map { it.first }.toSet())
    assertNotNull("record cached for offline viewing", engine.cachedRecord("job-1"))
  }

  @Test
  fun lostResponseIsRetriedAndTheServerDeduplicates(): Unit = runBlocking {
    var capturePuts = 0
    server { r ->
      if (r.path!!.startsWith("/v1/captures/")) {
        capturePuts++
        // First attempt: stored, but the response never made it back (here: a 502).
        if (capturePuts == 1) MockResponse().setResponseCode(502) else MockResponse().setBody("""{"status":"duplicate"}""")
      } else MockResponse().setBody("{}")
    }
    engine.runOnce()
    assertEquals("PENDING", allItems()["capture:cap-1"]!!.first)
    now += 60_000
    engine.runOnce()
    val (state, attempts, _) = allItems()["capture:cap-1"]!!
    assertEquals("DONE", state)
    assertEquals(2, attempts)
    assertEquals(2, capturePuts)
  }

  @Test
  fun conflictingBytesAreRejectedButTheEvidenceStays(): Unit = runBlocking {
    server { r ->
      if (r.path!!.startsWith("/v1/captures/")) MockResponse().setResponseCode(409).setBody("""{"detail":"capture id already stored with different image bytes"}""")
      else MockResponse().setBody("{}")
    }
    engine.runOnce()
    assertEquals("FAILED", allItems()["capture:cap-1"]!!.first)
    assertNotNull(db.captureDao().byId("cap-1"))
    assertTrue(File(dir, "evidence/walk-1/cap-1.jpg").exists())
    // A rejected capture will never upload; the job still finalizes so the record isn't stuck.
    assertEquals("DONE", allItems()["finalize:job-1"]!!.first)
  }

  @Test
  fun captureArrivingBeforeItsJobIsRetried(): Unit = runBlocking {
    var jobPuts = 0
    server { r ->
      when {
        r.path == "/v1/jobs/job-1" -> if (++jobPuts == 1) MockResponse().setResponseCode(503) else MockResponse().setBody("{}")
        r.path!!.startsWith("/v1/captures/") ->
            if (jobPuts < 2) MockResponse().setResponseCode(409).setBody("""{"detail":"unknown job; upload the job first"}""")
            else MockResponse().setResponseCode(201).setBody("{}")
        else -> MockResponse().setBody("{}")
      }
    }
    engine.runOnce()
    assertEquals("PENDING", allItems()["capture:cap-1"]!!.first)
    now += 60_000
    engine.runOnce()
    assertEquals(setOf("DONE"), allItems().values.map { it.first }.toSet())
  }
}
