package com.fieldcapture.glasses

import android.content.Context
import android.net.Uri
import android.util.Log
import com.meta.wearable.dat.mockdevice.MockDeviceKit
import com.meta.wearable.dat.mockdevice.api.GlassesModel
import com.meta.wearable.dat.mockdevice.api.MockGlasses
import com.meta.wearable.dat.mockdevice.api.camera.CameraFacing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Drives Mock Device Kit's simulated Ray-Ban Meta glasses: the stand-in for hardware during
 * development, tests and the demo. Every method maps one-to-one onto an MDK call so the debug panel
 * (and the disconnect drill in the demo) exercise exactly what the SDK simulates, nothing more.
 */
class MockGlassesController(context: Context) {
  private val kit = MockDeviceKit.getInstance(context.applicationContext)
  private var glasses: MockGlasses? = null

  data class State(
      val enabled: Boolean = false,
      val paired: Boolean = false,
      val poweredOn: Boolean = false,
      val unfolded: Boolean = false,
      val donned: Boolean = false,
      val feed: Feed? = null,
      val lastError: String? = null,
  )

  enum class Feed { PHONE_BACK_CAMERA, PHONE_FRONT_CAMERA, VIDEO_FILE }

  private val _state = MutableStateFlow(State())
  val state: StateFlow<State> = _state.asStateFlow()

  /** Swaps the real glasses transport for MDK. Also initializes `Wearables` if needed. */
  fun enable() {
    if (!kit.isEnabled) kit.enable()
    _state.update { it.copy(enabled = true) }
  }

  /**
   * Pairs a simulated pair and puts it on the wearer: powered on, unfolded, donned, with the phone's
   * back camera as the feed. The phone camera stands in for the glasses camera, and the feed has
   * to be set before a stream starts (MDK can crash on an empty feed).
   */
  fun pairAndWear(feed: Feed = Feed.PHONE_BACK_CAMERA) {
    enable()
    val device = glasses ?: pair() ?: return
    run("powerOn") { device.powerOn() }
    run("unfold") { device.unfold() }
    run("don") { device.don() }
    _state.update { it.copy(poweredOn = true, unfolded = true, donned = true) }
    when (feed) {
      Feed.PHONE_BACK_CAMERA -> setPhoneCamera(CameraFacing.BACK)
      Feed.PHONE_FRONT_CAMERA -> setPhoneCamera(CameraFacing.FRONT)
      Feed.VIDEO_FILE -> Unit // set via setVideoFeed(uri)
    }
  }

  fun powerOn() = withGlasses("powerOn") {
    it.powerOn()
    _state.update { s -> s.copy(poweredOn = true) }
  }

  /** Simulates the battery dying or the glasses being switched off mid-walk. */
  fun powerOff() = withGlasses("powerOff") {
    it.powerOff()
    _state.update { s -> s.copy(poweredOn = false, unfolded = false, donned = false) }
  }

  fun fold() = withGlasses("fold") {
    it.fold()
    _state.update { s -> s.copy(unfolded = false, donned = false) }
  }

  fun unfold() = withGlasses("unfold") {
    it.unfold()
    _state.update { s -> s.copy(unfolded = true) }
  }

  fun don() = withGlasses("don") {
    it.don()
    _state.update { s -> s.copy(donned = true, unfolded = true) }
  }

  fun doff() = withGlasses("doff") {
    it.doff()
    _state.update { s -> s.copy(donned = false) }
  }

  /** Single cap-touch tap: the glasses pause or resume the session. */
  fun tap() = withGlasses("tap") { it.services.captouch.tap() }

  /** Cap-touch tap-and-hold: the glasses stop the session. */
  fun tapAndHold() = withGlasses("tapAndHold") { it.services.captouch.tapAndHold() }

  /** Streams a recorded HEVC (h.265) video instead of the phone camera. */
  fun setVideoFeed(uri: Uri) = withGlasses("setCameraFeed(uri)") {
    it.services.camera.setCameraFeed(uri)
    _state.update { s -> s.copy(feed = Feed.VIDEO_FILE) }
  }

  /** Still returned by `Stream.capturePhoto()` when the feed is a video file (a phone-camera feed wins). */
  fun setCapturedImage(uri: Uri) = withGlasses("setCapturedImage") { it.services.camera.setCapturedImage(uri) }

  /** Tears down MDK. Tests call this so each starts from a clean kit (it is a process singleton). */
  fun disable() {
    glasses?.let { device -> run("unpair") { kit.unpairDevice(device) } }
    glasses = null
    if (kit.isEnabled) kit.disable()
    _state.value = State()
  }

  private fun setPhoneCamera(facing: CameraFacing) = withGlasses("setCameraFeed($facing)") {
    it.services.camera.setCameraFeed(facing)
    _state.update { s ->
      s.copy(feed = if (facing == CameraFacing.FRONT) Feed.PHONE_FRONT_CAMERA else Feed.PHONE_BACK_CAMERA)
    }
  }

  private fun pair(): MockGlasses? =
      kit.pairGlasses(GlassesModel.RAYBAN_META)
          .fold(
              onSuccess = { device ->
                glasses = device
                _state.update { it.copy(paired = true, lastError = null) }
                device
              },
              onFailure = { error, _ ->
                fail("pairGlasses", error.description)
                null
              },
          )

  private inline fun withGlasses(op: String, block: (MockGlasses) -> Unit) {
    val device = glasses ?: return fail(op, "no mock glasses paired")
    run(op) { block(device) }
  }

  private inline fun run(op: String, block: () -> Unit) {
    try {
      block()
    } catch (e: Exception) {
      fail(op, e.message ?: e.javaClass.simpleName)
    }
  }

  private fun fail(op: String, message: String) {
    Log.e(TAG, "$op failed: $message")
    _state.update { it.copy(lastError = "$op: $message") }
  }

  private companion object {
    const val TAG = "FieldCapture:Mock"
  }
}
