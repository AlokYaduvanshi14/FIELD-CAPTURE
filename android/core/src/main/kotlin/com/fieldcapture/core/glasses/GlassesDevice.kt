package com.fieldcapture.core.glasses

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The app's view of a pair of camera glasses. This is the port everything outside the `glasses`
 * module talks to. `DatGlassesDevice` adapts Meta's DAT SDK (real glasses or Mock Device Kit) to
 * it, and the tests use an in-memory fake. Nothing here mentions DAT types, so session logic,
 * capture orchestration and quality checks can be tested on a plain JVM.
 */
interface GlassesDevice {
  /** Whether the app is registered with the glasses platform (Meta AI app / mock). */
  val registration: StateFlow<RegistrationStatus>

  /** Whether a pair of glasses is paired and linked right now. Independent of any session. */
  val availability: StateFlow<DeviceAvailability>

  /** State of the current capture session (DAT `DeviceSession` + camera `Stream`). */
  val session: StateFlow<GlassesSessionStatus>

  /** Live luma frames from the camera stream while [session] is STREAMING. Hot, may drop frames. */
  val frames: Flow<LumaFrame>

  /** Non-state notifications: stream warnings and errors. */
  val events: Flow<GlassesEvent>

  /**
   * Creates and starts a new session with the camera stream attached. Fire-and-forget: observe
   * [session]. A STOPPED session can't be restarted (SDK rule), so every call builds a new one.
   */
  fun startSession()

  /** STREAMING -> PAUSED. No-op in any other phase. */
  fun pause()

  /** PAUSED -> STREAMING. No-op in any other phase. */
  fun resume()

  /** Ends the session. Ends with [StopReason.REQUESTED]. */
  fun stop()

  /** Takes a still through the glasses while streaming. Fails if not streaming. */
  suspend fun capturePhoto(): Result<CapturedPhoto>
}

enum class RegistrationStatus { UNAVAILABLE, AVAILABLE, REGISTERING, REGISTERED, UNREGISTERING }

sealed interface DeviceAvailability {
  /** No glasses paired or discovered. */
  data object NoDevice : DeviceAvailability

  /** Paired, but the link is down (powered off, out of range, folded). */
  data class Disconnected(val name: String) : DeviceAvailability

  data class Connected(
      val name: String,
      val batteryPercent: Int?,
      val isDonned: Boolean?,
      /** False when folded. Null when the SDK doesn't know. */
      val isHingeOpen: Boolean? = null,
  ) : DeviceAvailability
}

enum class SessionPhase { IDLE, CONNECTING, STREAMING, PAUSED, STOPPING, STOPPED }

/** Why a session ended. Only meaningful when phase is STOPPED. */
enum class StopReason {
  /** The app (or the wearer's tap-and-hold) asked for it. */
  REQUESTED,
  /** The link dropped: power off, out of range, Bluetooth lost. */
  DEVICE_LOST,
  /** Glasses folded or taken off. */
  HINGE_CLOSED,
  THERMAL,
  BATTERY,
  /**
   * The glasses ended it while still linked: a tap-and-hold, or another experience taking the
   * camera. DAT doesn't say which.
   */
  ENDED_ON_GLASSES,
  /** SDK error, e.g. a stream failed to start. */
  ERROR,
}

data class GlassesSessionStatus(
    val phase: SessionPhase,
    val stopReason: StopReason? = null,
    val detail: String? = null,
) {
  companion object {
    val Idle = GlassesSessionStatus(SessionPhase.IDLE)
  }
}

sealed interface GlassesEvent {
  data class Warning(val message: String) : GlassesEvent

  data class Error(val message: String) : GlassesEvent
}

/**
 * Grayscale view of one stream frame.
 *
 * DAT documents uncompressed frames only as "decoded YUV pixel data" and leaves the exact layout
 * (I420, NV12, NV21) unstated. Every YUV 4:2:0 layout starts with a full-resolution Y plane, so the
 * adapter keeps only that. Quality checks (blur, brightness) and the grayscale preview only need
 * luma.
 */
class LumaFrame(
    val width: Int,
    val height: Int,
    val luma: ByteArray,
    val timestampUs: Long,
) {
  init {
    require(width > 0 && height > 0) { "Frame dimensions must be positive: ${width}x$height" }
    require(luma.size == width * height) {
      "Luma buffer is ${luma.size} bytes, expected ${width * height} for ${width}x$height"
    }
  }
}

enum class PhotoSource {
  /** `Stream.capturePhoto()`: a still sent over the glasses link. */
  GLASSES_PHOTO,
}

/** A JPEG-encoded still, with its luma for on-device quality checks. */
class CapturedPhoto(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val luma: LumaFrame,
    val source: PhotoSource,
)
