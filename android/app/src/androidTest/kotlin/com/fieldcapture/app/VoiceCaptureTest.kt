package com.fieldcapture.app

import android.Manifest
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fieldcapture.app.capture.CaptureCoordinator
import com.fieldcapture.app.capture.EvidenceStore
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.data.FieldCaptureDatabase
import com.fieldcapture.app.session.Announcer
import com.fieldcapture.app.session.WalkthroughController
import com.fieldcapture.app.voice.InjectedSpeechSource
import com.fieldcapture.app.voice.VoiceRouter
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.session.Messages
import com.fieldcapture.core.session.WalkPhase
import com.fieldcapture.core.voice.Replies
import com.fieldcapture.glasses.DatGlassesDevice
import com.fieldcapture.glasses.MockGlassesController
import java.io.File
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Voice command to saved evidence, end to end on the phone: transcript -> parser -> policy ->
 * walk-through / capture coordinator -> DAT capturePhoto via Mock Device Kit -> JPEG on disk +
 * Room row. Only the microphone is replaced (typed transcripts), because speech can't be scripted.
 */
@RunWith(AndroidJUnit4::class)
class VoiceCaptureTest {
  @get:Rule
  val permissions: GrantPermissionRule =
      GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.CAMERA)

  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var scope: CoroutineScope
  private lateinit var mock: MockGlassesController
  private lateinit var glasses: DatGlassesDevice
  private lateinit var db: FieldCaptureDatabase
  private lateinit var walkthrough: WalkthroughController
  private lateinit var mic: InjectedSpeechSource
  private lateinit var evidenceDir: File
  private val spoken: MutableList<String> = Collections.synchronizedList(mutableListOf())

  @Before
  fun setUp(): Unit = runBlocking {
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    db = FieldCaptureDatabase.inMemory(context)
    evidenceDir = File(context.cacheDir, "evidence-test").apply { deleteRecursively() }
    mock = MockGlassesController(context)
    withContext(Dispatchers.Main) {
      mock.pairAndWear(MockGlassesController.Feed.VIDEO_FILE)
      setFeed()
      glasses = DatGlassesDevice(scope)
      glasses.startObserving()
      val announcer = Announcer { spoken += it }
      walkthrough = WalkthroughController(scope, glasses, db.sessionDao(), announcer)
      val captures = CaptureCoordinator(glasses, walkthrough, db.captureDao(), EvidenceStore(evidenceDir), announcer)
      mic = InjectedSpeechSource()
      VoiceRouter(scope, listOf(mic), walkthrough, captures, db.captureDao(), announcer, canStartWalkthrough = { true }, ack = {})
    }
    withTimeout(10_000) { glasses.availability.first { it is DeviceAvailability.Connected } }
  }

  @After
  fun tearDown(): Unit = runBlocking {
    withContext(Dispatchers.Main) {
      walkthrough.stop()
      glasses.stop()
    }
    delay(500)
    withContext(Dispatchers.Main) {
      scope.cancel()
      mock.disable()
    }
    db.close()
  }

  @Test
  fun fullWalkthroughByVoice(): Unit = runBlocking {
    say("Start walk-through.")
    awaitPhase(WalkPhase.ACTIVE)
    val walkthroughId = walkthrough.ids.value!!.walkthroughId

    say("Capture nameplate.")
    val nameplate = awaitCapture(walkthroughId) { it.type == "NAMEPLATE" }
    assertEvidenceOnDisk(nameplate)

    say("Capture damage, kitchen, north wall.")
    val damage = awaitCapture(walkthroughId) { it.type == "DAMAGE" && it.surface == "north wall" }
    assertEquals("kitchen", damage.room)
    assertEquals(false, damage.roomInferred)
    assertEvidenceOnDisk(damage)

    say("Note: subfloor soft by the cabinet")
    val note = awaitCapture(walkthroughId) { it.type == "NOTE" }
    assertEquals("subfloor soft by the cabinet", note.noteText)
    assertEquals("kitchen", note.room) // carried over from the last capture
    assertEquals(true, note.roomInferred)

    say("capture damage ceiling")
    val ceiling = awaitCapture(walkthroughId) { it.surface == "ceiling" }
    assertEquals("kitchen", ceiling.room)
    assertEquals(true, ceiling.roomInferred)

    say("retake")
    val retake = awaitCapture(walkthroughId) { it.surface == "ceiling" && it.retakeCount == 1 }
    val all = db.captureDao().forWalkthrough(walkthroughId).first()
    assertEquals("old capture kept and marked", retake.id, all.first { it.id == ceiling.id }.supersededBy)

    say("pause")
    awaitPhase(WalkPhase.PAUSED)
    say("capture nameplate")
    awaitSpoken(Replies.PAUSED)
    say("resume")
    awaitPhase(WalkPhase.ACTIVE)

    say("end walk-through")
    awaitPhase(WalkPhase.STOPPED)

    val photos = db.captureDao().forWalkthrough(walkthroughId).first().filter { it.type != "NOTE" }
    assertEquals("nameplate, damage, ceiling, retake; nothing while paused", 4, photos.size)
  }

  @Test
  fun notesStillWorkWhileGlassesAreDisconnected(): Unit = runBlocking {
    say("start walkthrough")
    awaitPhase(WalkPhase.ACTIVE)
    val walkthroughId = walkthrough.ids.value!!.walkthroughId
    withContext(Dispatchers.Main) { mock.powerOff() }
    awaitPhase(WalkPhase.RECONNECTING, 20_000)

    say("capture nameplate")
    awaitSpoken(Replies.NO_CAMERA)

    say("note water stain is spreading toward the window")
    val note = awaitCapture(walkthroughId) { it.type == "NOTE" }
    assertEquals("water stain is spreading toward the window", note.noteText)
    assertEquals(0, db.captureDao().forWalkthrough(walkthroughId).first().count { it.type != "NOTE" })
    assertTrue(spoken.any { it == Messages.drop(com.fieldcapture.core.glasses.StopReason.DEVICE_LOST) })
  }

  private fun say(text: String) = mic.say(text)

  private suspend fun awaitPhase(phase: WalkPhase, timeoutMs: Long = 20_000) {
    try {
      withTimeout(timeoutMs) { walkthrough.state.first { it.phase == phase } }
    } catch (e: Exception) {
      throw AssertionError("Expected $phase, still ${walkthrough.state.value}; spoken=$spoken", e)
    }
  }

  private suspend fun awaitCapture(walkthroughId: String, match: (CaptureEntity) -> Boolean): CaptureEntity =
      try {
        withTimeout(20_000) { db.captureDao().forWalkthrough(walkthroughId).first { list -> list.any(match) } }.first(match)
      } catch (e: Exception) {
        throw AssertionError("Capture not saved; spoken=$spoken", e)
      }

  private suspend fun awaitSpoken(message: String) {
    try {
      withTimeout(10_000) { while (message !in spoken) delay(50) }
    } catch (e: Exception) {
      throw AssertionError("Never said \"$message\"; spoken=$spoken", e)
    }
  }

  private fun assertEvidenceOnDisk(capture: CaptureEntity) {
    val file = File(assertNotNull(capture.imagePath).let { capture.imagePath!! })
    assertTrue("missing ${file.path}", file.exists() && file.length() > 0)
    assertEquals(EvidenceStore.sha256(file.readBytes()), capture.imageSha256)
    assertTrue("command-to-saved timing recorded", capture.capturedAt >= capture.commandAt!!)
  }

  private fun setFeed() {
    mock.setVideoFeed(asset("test_pattern_hevc.mp4"))
    mock.setCapturedImage(asset("test_still.jpg"))
  }

  private fun asset(name: String): Uri {
    val out = File(context.cacheDir, name)
    if (!out.exists()) {
      InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { input ->
        out.outputStream().use { input.copyTo(it) }
      }
    }
    return Uri.fromFile(out)
  }
}
