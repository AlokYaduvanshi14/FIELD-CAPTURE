package com.fieldcapture.app

import android.Manifest
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fieldcapture.core.glasses.SessionPhase
import com.fieldcapture.core.glasses.StopReason
import com.fieldcapture.glasses.DatGlassesDevice
import com.fieldcapture.glasses.MockGlassesController
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * Runs DatGlassesDevice against Mock Device Kit on a real phone or emulator:
 * `./gradlew :app:connectedDebugAndroidTest`.
 *
 * The feed is a synthetic HEVC test pattern, not the phone camera, so the test doesn't depend on
 * what the camera sees. These checks pin down how DAT really behaves (which states, in what order),
 * not only how our wrapper reacts.
 */
@RunWith(AndroidJUnit4::class)
class MockGlassesConnectivityTest {
  @get:Rule
  val permissions: GrantPermissionRule =
      GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.CAMERA)

  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var scope: CoroutineScope
  private lateinit var mock: MockGlassesController
  private lateinit var glasses: DatGlassesDevice

  @Before
  fun setUp(): Unit = runBlocking {
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    mock = MockGlassesController(context)
    withContext(Dispatchers.Main) {
      mock.pairAndWear(MockGlassesController.Feed.VIDEO_FILE)
      mock.setVideoFeed(asset("test_pattern_hevc.mp4"))
      mock.setCapturedImage(asset("test_still.jpg"))
      glasses = DatGlassesDevice(scope)
      glasses.startObserving()
    }
    assertEquals("mock setup error", null, mock.state.value.lastError)
  }

  @After
  fun tearDown(): Unit = runBlocking {
    withContext(Dispatchers.Main) {
      glasses.stop()
      scope.cancel()
      mock.disable()
    }
  }

  @Test
  fun streamsFramesCapturesPhotoAndStopsOnRequest(): Unit = runBlocking {
    startAndAwaitStreaming()

    val frame = withTimeout(10_000) { glasses.frames.first() }
    assertTrue("frame ${frame.width}x${frame.height}", frame.width > 0 && frame.height > 0)

    val photo = withContext(Dispatchers.Main) { glasses.capturePhoto() }.getOrThrow()
    assertTrue("jpeg is empty", photo.jpeg.isNotEmpty())

    withContext(Dispatchers.Main) { glasses.stop() }
    val stopped = awaitPhase(SessionPhase.STOPPED)
    assertEquals(StopReason.REQUESTED, stopped.stopReason)
  }

  @Test
  fun powerOffMidStreamIsReportedAsDeviceLost(): Unit = runBlocking {
    startAndAwaitStreaming()
    withContext(Dispatchers.Main) { mock.powerOff() }
    val stopped = awaitPhase(SessionPhase.STOPPED, timeoutMs = 20_000)
    assertEquals(StopReason.DEVICE_LOST, stopped.stopReason)
  }

  @Test
  fun capTouchTapPausesAndResumes(): Unit = runBlocking {
    startAndAwaitStreaming()
    withContext(Dispatchers.Main) { mock.tap() }
    awaitPhase(SessionPhase.PAUSED)
    withContext(Dispatchers.Main) { mock.tap() }
    awaitPhase(SessionPhase.STREAMING)
  }

  private suspend fun startAndAwaitStreaming() {
    withTimeout(10_000) { glasses.availability.first { it is com.fieldcapture.core.glasses.DeviceAvailability.Connected } }
    withContext(Dispatchers.Main) { glasses.startSession() }
    awaitPhase(SessionPhase.STREAMING, timeoutMs = 20_000)
  }

  private suspend fun awaitPhase(phase: SessionPhase, timeoutMs: Long = 10_000) =
      withTimeout(timeoutMs) { glasses.session.first { it.phase == phase } }

  private fun asset(name: String): Uri {
    val out = File(context.cacheDir, name)
    InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { input ->
      out.outputStream().use { input.copyTo(it) }
    }
    return Uri.fromFile(out)
  }
}
