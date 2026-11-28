package com.fieldcapture.glasses

import android.util.Log
import com.fieldcapture.core.glasses.CapturedPhoto
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.glasses.GlassesDevice
import com.fieldcapture.core.glasses.GlassesEvent
import com.fieldcapture.core.glasses.GlassesSessionStatus
import com.fieldcapture.core.glasses.LumaFrame
import com.fieldcapture.core.glasses.RegistrationStatus
import com.fieldcapture.core.glasses.SessionPhase
import com.fieldcapture.core.glasses.StopReason
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamError
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.DonState
import com.meta.wearable.dat.core.types.HingeState
import com.meta.wearable.dat.core.types.LinkState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [GlassesDevice] backed by Meta's Wearables Device Access Toolkit 1.1.0. The same code drives
 * real glasses and Mock Device Kit: MDK replaces the transport underneath `Wearables`, not the API.
 *
 * Lifecycle rules from the SDK that shape this class:
 * - `DeviceSession.start/stop/pause/resume` are fire-and-forget; truth comes from `state`.
 * - A capability can only be added once the session is STARTED, and only once per session (a
 *   resumed session keeps its camera).
 * - STOPPED is terminal. Reconnecting after a drop means a brand-new session.
 * - Raw (uncompressed) frames pause when the app leaves the foreground; the app therefore keeps the
 *   screen on during a walk-through (see docs/decisions.md).
 */
class DatGlassesDevice(
    private val scope: CoroutineScope,
    private val videoQuality: VideoQuality = VideoQuality.MEDIUM,
    private val frameRate: Int = 15,
) : GlassesDevice {

  private val _registration = MutableStateFlow(RegistrationStatus.UNAVAILABLE)
  override val registration: StateFlow<RegistrationStatus> = _registration.asStateFlow()

  private val _availability = MutableStateFlow<DeviceAvailability>(DeviceAvailability.NoDevice)
  override val availability: StateFlow<DeviceAvailability> = _availability.asStateFlow()

  private val _session = MutableStateFlow(GlassesSessionStatus.Idle)
  override val session: StateFlow<GlassesSessionStatus> = _session.asStateFlow()

  private val _frames =
      MutableSharedFlow<LumaFrame>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  override val frames: Flow<LumaFrame> = _frames.asSharedFlow()

  private val _events =
      MutableSharedFlow<GlassesEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  override val events: Flow<GlassesEvent> = _events.asSharedFlow()

  private var observing = false

  // Per-session state. Only touched from the main dispatcher of [scope].
  private var activeSession: DeviceSession? = null
  private var camera: Camera? = null
  private val sessionJobs = mutableListOf<Job>()
  private var sessionState = DeviceSessionState.IDLE
  private var streamState = StreamState.STOPPED
  private var stopRequested = false
  private var lastStreamError: StreamError? = null
  private var loggedFrameLayout = false
  private var linkWatchdog: Job? = null
  @Volatile private var stalledWindows = 0

  /** Start following registration and device state. Call after `Wearables.initialize()`. */
  fun startObserving() {
    if (observing) return
    observing = true
    scope.launch {
      _availability.collect { availability ->
        Log.i(TAG, "Availability $availability")
        val linkDown = availability !is DeviceAvailability.Connected || availability.isHingeOpen == false
        val session = activeSession
        if (linkDown && session != null && _session.value.phase in BUSY_PHASES) armLinkWatchdog(session)
      }
    }
    scope.launch { Wearables.registrationState.collect { _registration.value = it.toStatus() } }
    scope.launch {
      Wearables.devices.collectLatest { ids ->
        val metadata = ids.mapNotNull { Wearables.devicesMetadata[it] }
        if (metadata.isEmpty()) {
          _availability.value = DeviceAvailability.NoDevice
          return@collectLatest
        }
        combine(metadata) { it.toList() }
            .collect { devices ->
              // Several pairs can be known; prefer whichever is actually linked.
              val chosen = devices.firstOrNull { it.linkState == LinkState.CONNECTED } ?: devices.first()
              val name = chosen.name.ifBlank { "Meta glasses" }
              _availability.value =
                  if (chosen.linkState == LinkState.CONNECTED) {
                    DeviceAvailability.Connected(
                        name = name,
                        batteryPercent = chosen.batteryLevel.takeIf { it > 0 },
                        isDonned =
                            when (chosen.donState) {
                              DonState.DONNED -> true
                              DonState.DOFFED -> false
                              else -> null
                            },
                        isHingeOpen =
                            when (chosen.hingeState) {
                              HingeState.OPEN -> true
                              HingeState.CLOSED -> false
                              else -> null
                            },
                    )
                  } else {
                    DeviceAvailability.Disconnected(name)
                  }
            }
      }
    }
  }

  /** DAT camera permission (granted through the Meta AI app, or simulated by MDK). */
  suspend fun isCameraPermitted(): Boolean {
    var granted = false
    Wearables.checkPermissionStatus(Permission.CAMERA)
        .onSuccess { granted = it == PermissionStatus.Granted }
        .onFailure { error, _ -> Log.w(TAG, "Camera permission check failed: ${error.description}") }
    return granted
  }

  override fun startSession() {
    if (_session.value.phase in BUSY_PHASES) return
    stopRequested = false
    lastStreamError = null
    sessionState = DeviceSessionState.IDLE
    streamState = StreamState.STOPPED
    _session.value = GlassesSessionStatus(SessionPhase.CONNECTING)

    Wearables.createSession(AutoDeviceSelector())
        .fold(
            onSuccess = { created ->
              activeSession = created
              observeSession(created)
              created.start()
            },
            onFailure = { error, _ ->
              Log.e(TAG, "createSession failed: ${error.description}")
              _session.value =
                  GlassesSessionStatus(SessionPhase.STOPPED, StopReason.ERROR, error.description)
            },
        )
  }

  override fun pause() {
    activeSession?.pause()
  }

  override fun resume() {
    activeSession?.resume()
  }

  override fun stop() {
    val current = activeSession
    if (current == null) {
      if (_session.value.phase != SessionPhase.IDLE) {
        _session.value = GlassesSessionStatus(SessionPhase.STOPPED, StopReason.REQUESTED)
      }
      return
    }
    stopRequested = true
    current.stop()
  }

  override suspend fun capturePhoto(): Result<CapturedPhoto> {
    val stream = camera?.stream
    if (stream == null || _session.value.phase != SessionPhase.STREAMING) {
      return Result.failure(GlassesException("Glasses are not streaming"))
    }
    val photo =
        withTimeoutOrNull(PHOTO_TIMEOUT_MS) {
          stream
              .capturePhoto()
              .fold(
                  onSuccess = { Result.success(it) },
                  onFailure = { error, _ -> Result.failure(GlassesException(error.description)) },
              )
        } ?: return Result.failure(GlassesException("Photo transfer timed out after ${PHOTO_TIMEOUT_MS}ms"))
    return photo.mapCatching { withContext(Dispatchers.Default) { PhotoConversion.toCapturedPhoto(it) } }
  }

  private fun observeSession(session: DeviceSession) {
    // UNDISPATCHED so the collectors subscribe before start() runs and no transition is missed.
    sessionJobs +=
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
          session.errors.collect { error ->
            Log.e(TAG, "Session error: ${error.description}")
            _events.emit(GlassesEvent.Error(error.description))
          }
        }
    sessionJobs +=
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
          session.state.collect { state ->
            sessionState = state
            when (state) {
              DeviceSessionState.STARTED -> if (camera == null) attachCamera(session)
              DeviceSessionState.STOPPED -> onSessionStopped(session)
              else -> Unit
            }
            publishPhase()
          }
        }
  }

  private fun attachCamera(session: DeviceSession) {
    session
        .addCamera(
            StreamConfiguration(
                videoQuality = videoQuality,
                frameRate = frameRate,
                // Raw YUV so the phone can run quality checks on live frames without an HEVC
                // decoder. Trade-off: raw frames stop while the app is backgrounded.
                compressVideo = false,
            ),
        )
        .fold(
            onSuccess = { added ->
              camera = added
              observeStream(added.stream)
              added.stream.start().onFailure { error, _ ->
                Log.e(TAG, "Stream start failed: ${error.description}")
                scope.launch { _events.emit(GlassesEvent.Error(error.description)) }
              }
            },
            onFailure = { error, _ ->
              Log.e(TAG, "addCamera failed: ${error.description}")
              scope.launch { _events.emit(GlassesEvent.Error(error.description)) }
              session.stop()
            },
        )
  }

  private fun observeStream(stream: Stream) {
    sessionJobs +=
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
          stream.state.collect { state ->
            streamState = state
            publishPhase()
          }
        }
    sessionJobs +=
        scope.launch {
          stream.errorStream.collect { error ->
            lastStreamError = error
            Log.w(TAG, "Stream error: ${error.description}")
            _events.emit(GlassesEvent.Warning(error.description))
          }
        }
    val stats = FrameStats()
    sessionJobs +=
        scope.launch(Dispatchers.Default) {
          stream.videoStream.collect { frame ->
            stats.received++
            if (!loggedFrameLayout) {
              loggedFrameLayout = true
              Log.i(
                  TAG,
                  "First frame ${frame.width}x${frame.height}, compressed=${frame.isCompressed}, " +
                      "codecConfig=${frame.isCodecConfig}, buffer remaining=${frame.buffer.remaining()} " +
                      "capacity=${frame.buffer.capacity()}",
              )
            }
            if (frame.isCompressed) {
              stats.compressed++
              return@collect
            }
            // Skip the copy when nobody is looking (no preview, no capture in progress).
            if (_frames.subscriptionCount.value == 0) return@collect
            val luma = FrameConversion.lumaOf(frame)
            if (luma == null) {
              stats.unreadable++
              return@collect
            }
            stats.delivered++
            _frames.tryEmit(luma)
          }
        }
    sessionJobs +=
        scope.launch {
          while (true) {
            kotlinx.coroutines.delay(FRAME_STATS_INTERVAL_MS)
            Log.i(TAG, "Frames last ${FRAME_STATS_INTERVAL_MS / 1000}s: $stats, subscribers=${_frames.subscriptionCount.value}")
            // Diagnostic only: raw frames also stop legitimately when the app is backgrounded,
            // so a stall alone never ends a session.
            if (stats.received == 0 && _session.value.phase == SessionPhase.STREAMING) {
              if (++stalledWindows == 2) {
                Log.w(TAG, "Stream reports STREAMING but delivered no frames for ${2 * FRAME_STATS_INTERVAL_MS / 1000}s")
                _events.emit(GlassesEvent.Warning("Camera stream stalled"))
              }
            } else stalledWindows = 0
            stats.reset()
          }
        }
  }

  /** Frame counters, logged periodically: the first thing to check when the preview is blank. */
  private class FrameStats {
    @Volatile var received = 0
    @Volatile var compressed = 0
    @Volatile var unreadable = 0
    @Volatile var delivered = 0

    fun reset() {
      received = 0
      compressed = 0
      unreadable = 0
      delivered = 0
    }

    override fun toString() =
        "received=$received compressed=$compressed unreadable=$unreadable delivered=$delivered"
  }

  private fun publishPhase() {
    if (_session.value.phase == SessionPhase.STOPPED && activeSession == null) return
    val phase =
        when (sessionState) {
          DeviceSessionState.IDLE,
          DeviceSessionState.STARTING -> SessionPhase.CONNECTING
          DeviceSessionState.STARTED ->
              when (streamState) {
                StreamState.STREAMING -> SessionPhase.STREAMING
                StreamState.PAUSED -> SessionPhase.PAUSED
                else -> SessionPhase.CONNECTING
              }
          DeviceSessionState.PAUSED -> SessionPhase.PAUSED
          DeviceSessionState.STOPPING -> SessionPhase.STOPPING
          DeviceSessionState.STOPPED -> return
        }
    if (_session.value.phase != phase) {
      Log.i(TAG, "Phase $phase (session=$sessionState, stream=$streamState)")
      _session.value = GlassesSessionStatus(phase)
    }
  }

  private fun onSessionStopped(session: DeviceSession) {
    if (activeSession !== session) return
    scope.launch { finishStopped(session, stopReason()) }
  }

  private fun finishStopped(session: DeviceSession, reason: StopReason) {
    if (activeSession !== session) return
    Log.i(TAG, "Session stopped: $reason")
    linkWatchdog?.cancel()
    sessionJobs.forEach { it.cancel() }
    sessionJobs.clear()
    camera = null
    activeSession = null
    _session.value = GlassesSessionStatus(SessionPhase.STOPPED, reason)
  }

  /**
   * Found on Mock Device Kit: powering the glasses off ~20 ms after a photo transfer closes the
   * device channels, but the DeviceSession never reaches STOPPED; the app would believe it is
   * still streaming indefinitely. When the link reports down and the session hasn't stopped
   * within [LINK_LOST_GRACE_MS], stop it ourselves and report the drop, so recovery starts.
   */
  private fun armLinkWatchdog(session: DeviceSession) {
    linkWatchdog?.cancel()
    linkWatchdog = scope.launch {
      kotlinx.coroutines.delay(LINK_LOST_GRACE_MS)
      if (activeSession !== session || _session.value.phase == SessionPhase.STOPPED) return@launch
      val hinge = (_availability.value as? DeviceAvailability.Connected)?.isHingeOpen == false
      Log.w(TAG, "Link down for ${LINK_LOST_GRACE_MS} ms but session still ${_session.value.phase}; forcing stop")
      _events.emit(GlassesEvent.Warning("Glasses link lost without a session stop; recovered by watchdog"))
      session.stop()
      kotlinx.coroutines.delay(2_000)
      finishStopped(session, if (hinge) StopReason.HINGE_CLOSED else StopReason.DEVICE_LOST)
    }
  }

  /**
   * Works out why the session ended. The SDK only reports STOPPED; the cause comes from what
   * happened just before it: our own stop() call, the last stream error, or the link dropping.
   */
  private suspend fun stopReason(): StopReason {
    if (stopRequested) return StopReason.REQUESTED
    when (lastStreamError) {
      StreamError.HINGE_CLOSED -> return StopReason.HINGE_CLOSED
      StreamError.THERMAL_HOT -> return StopReason.THERMAL
      StreamError.BATTERY_LOW,
      StreamError.PEAK_POWER_LIMIT -> return StopReason.BATTERY
      else -> Unit
    }
    // Link and hinge state can land a moment after the session stops; give them a short window.
    // Measured on Mock Device Kit: a fold stops the session with "Session ended by device" and no
    // HINGE_CLOSED stream error while the link stays up, so the hinge state is the only way to
    // tell a fold from a tap-and-hold.
    val settled =
        withTimeoutOrNull(LINK_SETTLE_MS) {
          _availability.first { it !is DeviceAvailability.Connected || it.isHingeOpen == false }
        }
    return when {
      settled == null -> StopReason.ENDED_ON_GLASSES
      settled is DeviceAvailability.Connected -> StopReason.HINGE_CLOSED
      else -> StopReason.DEVICE_LOST
    }
  }

  private fun RegistrationState.toStatus(): RegistrationStatus =
      when (this) {
        RegistrationState.REGISTERED -> RegistrationStatus.REGISTERED
        RegistrationState.REGISTERING -> RegistrationStatus.REGISTERING
        RegistrationState.UNREGISTERING -> RegistrationStatus.UNREGISTERING
        RegistrationState.AVAILABLE -> RegistrationStatus.AVAILABLE
        else -> RegistrationStatus.UNAVAILABLE
      }

  private companion object {
    const val TAG = "FieldCapture:Glasses"
    const val PHOTO_TIMEOUT_MS = 10_000L
    const val LINK_SETTLE_MS = 1_500L
    const val FRAME_STATS_INTERVAL_MS = 5_000L
    const val LINK_LOST_GRACE_MS = 3_000L
    val BUSY_PHASES = setOf(SessionPhase.CONNECTING, SessionPhase.STREAMING, SessionPhase.PAUSED, SessionPhase.STOPPING)
  }
}

class GlassesException(message: String) : Exception(message)
