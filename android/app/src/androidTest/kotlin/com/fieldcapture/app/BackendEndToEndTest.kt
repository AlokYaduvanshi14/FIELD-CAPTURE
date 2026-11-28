package com.fieldcapture.app

import android.Manifest
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fieldcapture.app.capture.CaptureCoordinator
import com.fieldcapture.app.capture.EvidenceStore
import com.fieldcapture.app.data.FieldCaptureDatabase
import com.fieldcapture.app.session.Announcer
import com.fieldcapture.app.session.WalkthroughController
import com.fieldcapture.app.session.WalkthroughListener
import com.fieldcapture.app.sync.BackendClient
import com.fieldcapture.app.sync.DeviceInfoPayload
import com.fieldcapture.app.sync.SyncEngine
import com.fieldcapture.app.voice.InjectedSpeechSource
import com.fieldcapture.app.voice.VoiceRouter
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.session.WalkPhase
import com.fieldcapture.glasses.DatGlassesDevice
import com.fieldcapture.glasses.MockGlassesController
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Whole system: voice -> Mock Device Kit glasses -> quality gate -> local storage -> offline queue ->
 * the real Python back office (over `adb reverse tcp:8000 tcp:8000`) -> extraction -> estimate ->
 * validated job record back on the phone. Skipped when the back office isn't reachable.
 *
 * Includes an outage in the middle: the glasses power off, and uploads happen afterwards.
 */
@RunWith(AndroidJUnit4::class)
class BackendEndToEndTest {
  @get:Rule
  val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.CAMERA)

  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val token = InstrumentationRegistry.getArguments().getString("backendToken") ?: "dev-token"
  private val client = BackendClient({ "http://127.0.0.1:8000" }, { token })
  private lateinit var scope: CoroutineScope
  private lateinit var mock: MockGlassesController
  private lateinit var glasses: DatGlassesDevice
  private lateinit var db: FieldCaptureDatabase
  private lateinit var walkthrough: WalkthroughController
  private lateinit var sync: SyncEngine
  private lateinit var mic: InjectedSpeechSource

  @Before
  fun setUp(): Unit = runBlocking {
    assumeTrue("back office not reachable on 127.0.0.1:8000 (adb reverse?)", withContext(Dispatchers.IO) { client.health() }.code == 200)
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    db = FieldCaptureDatabase.inMemory(context)
    val dir = File(context.cacheDir, "e2e").apply { deleteRecursively() }
    sync = SyncEngine(db, client, File(dir, "records"), { DeviceInfoPayload("Simulated Ray-Ban Meta (Mock Device Kit)", true, "1.1.0", "Redmi 10 (test)", "Android 13", "e2e") })
    mock = MockGlassesController(context)
    withContext(Dispatchers.Main) {
      mock.pairAndWear(MockGlassesController.Feed.VIDEO_FILE)
      mock.setVideoFeed(asset("test_pattern_hevc.mp4"))
      mock.setCapturedImage(asset("test_still.jpg"))
      glasses = DatGlassesDevice(scope).also { it.startObserving() }
      val announcer = Announcer {}
      walkthrough = WalkthroughController(scope, glasses, db.sessionDao(), announcer,
          listener = WalkthroughListener { jobId, phase -> if (phase == WalkPhase.STOPPED) sync.onWalkthroughEnded(jobId) else sync.onJobChanged(jobId) })
      val captures = CaptureCoordinator(glasses, walkthrough, db.captureDao(), EvidenceStore(File(dir, "evidence")), announcer,
          onSaved = { capture, superseded -> sync.onCaptureSaved(capture, superseded) })
      mic = InjectedSpeechSource()
      VoiceRouter(scope, listOf(mic), walkthrough, captures, db.captureDao(), announcer, canStartWalkthrough = { true }, ack = {})
    }
    withTimeout(10_000) { glasses.availability.first { it is DeviceAvailability.Connected } }
  }

  @After
  fun tearDown(): Unit = runBlocking {
    if (!::scope.isInitialized) return@runBlocking
    withContext(Dispatchers.Main) { walkthrough.stop(); glasses.stop() }
    delay(500)
    withContext(Dispatchers.Main) { scope.cancel(); mock.disable() }
    db.close()
  }

  @Test
  fun voiceWalkthroughBecomesAValidatedJobRecord(): Unit = runBlocking {
    mic.say("start walk-through")
    awaitPhase(WalkPhase.ACTIVE)
    val jobId = walkthrough.ids.value!!.jobId
    mic.say("capture nameplate")
    awaitCaptures(jobId, 1)
    mic.say("capture damage kitchen north wall")
    awaitCaptures(jobId, 2)
    withContext(Dispatchers.Main) { mock.powerOff() }
    awaitPhase(WalkPhase.RECONNECTING, 20_000)
    mic.say("note subfloor soft by the cabinet")
    awaitCaptures(jobId, 3)
    withContext(Dispatchers.Main) { mock.powerOn(); mock.unfold(); mock.don(); mock.setVideoFeed(asset("test_pattern_hevc.mp4")); mock.setCapturedImage(asset("test_still.jpg")) }
    awaitPhase(WalkPhase.ACTIVE, 30_000)
    mic.say("end walk-through")
    awaitPhase(WalkPhase.STOPPED)

    // Run sync passes until the record comes back complete (extraction is asynchronous).
    var record: JsonObject? = null
    withTimeout(120_000) {
      while (true) {
        sync.runOnce()
        record = sync.refreshRecord(jobId)?.let { Json.parseToJsonElement(it).jsonObject }
        val status = record?.get("processing_status")?.jsonPrimitive?.content
        if (status == "complete" || status == "partial" || status == "failed") break
        delay(1_000)
      }
    }
    val r = record!!
    android.util.Log.i("FieldCapture:E2E", "record: $r")
    assertEquals(3, r["captures"]!!.jsonArray.size)
    val session = r["sessions"]!!.jsonArray[0].jsonObject
    assertTrue("disconnect recorded: $session", session["disconnects"]!!.jsonArray.isNotEmpty())
    assertEquals("Simulated Ray-Ban Meta (Mock Device Kit)", r["device"]!!.jsonObject["glasses_model"]!!.jsonPrimitive.content)
    val notes = r["observations"]!!.jsonObject["notes"]!!.jsonArray
    assertEquals(1, notes.size)
    val codes = r["estimate"]!!.jsonObject["line_items"]!!.jsonArray.map { it.jsonObject["code"]!!.jsonPrimitive.content }
    assertTrue("subfloor note -> SUBFL-REP: $codes", "SUBFL-REP" in codes)
  }

  private suspend fun awaitPhase(phase: WalkPhase, timeoutMs: Long = 20_000) =
      withTimeout(timeoutMs) { walkthrough.state.first { it.phase == phase } }

  private suspend fun awaitCaptures(jobId: String, n: Int) =
      withTimeout(30_000) { while (db.captureDao().forJob(jobId).size < n) delay(100) }

  private fun asset(name: String): Uri {
    val out = File(context.cacheDir, name)
    if (!out.exists()) {
      InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { input -> out.outputStream().use { input.copyTo(it) } }
    }
    return Uri.fromFile(out)
  }
}
