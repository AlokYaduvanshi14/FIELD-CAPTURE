package com.fieldcapture.app

import android.Manifest
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fieldcapture.app.data.FieldCaptureDatabase
import com.fieldcapture.app.data.JobEntity
import com.fieldcapture.app.data.WalkthroughEntity
import com.fieldcapture.app.session.Announcer
import com.fieldcapture.app.session.WalkthroughController
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.session.JournalType
import com.fieldcapture.core.session.Messages
import com.fieldcapture.core.session.WalkPhase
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The walk-through survives what happens on a real site: the glasses dying, being folded, the
 * wearer ending the session from the glasses, and the app process being killed. Real DAT 1.1.0 +
 * Mock Device Kit, real Room (in memory), with spoken messages recorded.
 */
@RunWith(AndroidJUnit4::class)
class WalkthroughRecoveryTest {
  @get:Rule
  val permissions: GrantPermissionRule =
      GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.CAMERA)

  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var scope: CoroutineScope
  private lateinit var mock: MockGlassesController
  private lateinit var glasses: DatGlassesDevice
  private lateinit var db: FieldCaptureDatabase
  private lateinit var controller: WalkthroughController
  private val spoken: MutableList<String> = Collections.synchronizedList(mutableListOf())

  @Before
  fun setUp(): Unit = runBlocking {
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    db = FieldCaptureDatabase.inMemory(context)
    mock = MockGlassesController(context)
    withContext(Dispatchers.Main) {
      mock.pairAndWear(MockGlassesController.Feed.VIDEO_FILE)
      setFeed()
      glasses = DatGlassesDevice(scope)
      glasses.startObserving()
      controller = WalkthroughController(scope, glasses, db.sessionDao(), Announcer { spoken += it })
    }
    withTimeout(10_000) { glasses.availability.first { it is DeviceAvailability.Connected } }
  }

  @After
  fun tearDown(): Unit = runBlocking {
    withContext(Dispatchers.Main) {
      controller.stop()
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
  fun powerLossMidWalkReconnectsIntoTheSameWalkthrough(): Unit = runBlocking {
    startAndAwaitActive()
    val walkthroughId = controller.ids.value!!.walkthroughId

    withContext(Dispatchers.Main) { mock.powerOff() }
    awaitPhase(WalkPhase.RECONNECTING, 20_000)
    assertTrue(controller.state.value.isOpen)

    withContext(Dispatchers.Main) {
      mock.powerOn()
      mock.unfold()
      mock.don()
      setFeed()
    }
    awaitPhase(WalkPhase.ACTIVE, 30_000)
    assertEquals("same walk-through after reconnect", walkthroughId, controller.ids.value!!.walkthroughId)

    // The new DAT session really works: a still comes back.
    val photo = withContext(Dispatchers.Main) { glasses.capturePhoto() }
    assertTrue("capture after reconnect: ${photo.exceptionOrNull()}", photo.isSuccess)

    val types = journal(walkthroughId)
    assertTrue("journal: $types", types.containsAll(listOf("WALK_STARTED", "GLASSES_CONNECTED", "DEVICE_LOST", "RECONNECTED")))
    awaitSpoken(Messages.RECONNECTED)
  }

  @Test
  fun foldingTheGlassesReconnectsOnUnfold(): Unit = runBlocking {
    startAndAwaitActive()
    withContext(Dispatchers.Main) { mock.fold() }
    awaitPhase(WalkPhase.RECONNECTING, 20_000)
    // DAT gives no HINGE_CLOSED stream error for a fold; we classify it from the hinge state.
    assertEquals(com.fieldcapture.core.glasses.StopReason.HINGE_CLOSED, controller.state.value.lastDropReason)
    awaitSpoken(Messages.drop(com.fieldcapture.core.glasses.StopReason.HINGE_CLOSED))
    withContext(Dispatchers.Main) {
      mock.unfold()
      mock.don()
      setFeed()
    }
    awaitPhase(WalkPhase.ACTIVE, 30_000)
  }

  @Test
  fun tapAndHoldSuspendsUntilResume(): Unit = runBlocking {
    startAndAwaitActive()
    withContext(Dispatchers.Main) { mock.tapAndHold() }
    awaitPhase(WalkPhase.SUSPENDED, 20_000)
    delay(3_000)
    assertEquals("no automatic reconnect", WalkPhase.SUSPENDED, controller.state.value.phase)
    withContext(Dispatchers.Main) { controller.resume() }
    awaitPhase(WalkPhase.ACTIVE, 20_000)
  }

  @Test
  fun pauseAndResumeKeepTheSameGlassesSession(): Unit = runBlocking {
    startAndAwaitActive()
    withContext(Dispatchers.Main) { controller.pause() }
    awaitPhase(WalkPhase.PAUSED)
    withContext(Dispatchers.Main) { controller.resume() }
    awaitPhase(WalkPhase.ACTIVE, 20_000)
    val types = journal(controller.ids.value!!.walkthroughId)
    assertTrue("journal: $types", types.containsAll(listOf("PAUSED", "RESUMED")))
  }

  @Test
  fun unfinishedWalkthroughIsRestoredWithoutStartingTheCamera(): Unit = runBlocking {
    // Simulate a process death: an unfinished walk-through left in the journal.
    val dao = db.sessionDao()
    dao.createJobWithWalkthrough(
        JobEntity("job-1", 1_000, "Killed walk-through"),
        WalkthroughEntity("walk-1", "job-1", 1_000, null, WalkPhase.ACTIVE.name, 2_000),
    )
    assertTrue(withContext(Dispatchers.Main) { controller.restoreUnfinished() })
    awaitPhase(WalkPhase.SUSPENDED)
    assertEquals("walk-1", controller.ids.value!!.walkthroughId)
    delay(1_000)
    assertEquals(com.fieldcapture.core.glasses.SessionPhase.IDLE, glasses.session.value.phase)

    withContext(Dispatchers.Main) { controller.resume() }
    awaitPhase(WalkPhase.ACTIVE, 20_000)
    assertTrue(journal("walk-1").containsAll(listOf(JournalType.APP_RESTORED.name, JournalType.RESUMED.name)))
  }

  private suspend fun startAndAwaitActive() {
    withContext(Dispatchers.Main) { controller.start("test") }
    awaitPhase(WalkPhase.ACTIVE, 20_000)
  }

  private suspend fun awaitPhase(phase: WalkPhase, timeoutMs: Long = 10_000) {
    try {
      withTimeout(timeoutMs) { controller.state.first { it.phase == phase } }
    } catch (e: Exception) {
      throw AssertionError("Expected $phase, still ${controller.state.value} after ${timeoutMs}ms", e)
    }
  }

  // Effects (like announcements) run just after the state changes, so wait rather than assert.
  private suspend fun awaitSpoken(message: String) {
    try {
      withTimeout(5_000) { while (message !in spoken) delay(50) }
    } catch (e: Exception) {
      throw AssertionError("Never said \"$message\"; spoken=$spoken", e)
    }
  }

  private suspend fun journal(walkthroughId: String): List<String> {
    delay(300) // journal writes are asynchronous
    return db.sessionDao().events(walkthroughId).map { it.type }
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
