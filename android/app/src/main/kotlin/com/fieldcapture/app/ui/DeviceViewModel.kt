package com.fieldcapture.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fieldcapture.app.AppContainer
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.glasses.GlassesEvent
import com.fieldcapture.core.glasses.GlassesSessionStatus
import com.fieldcapture.core.glasses.LumaFrame
import com.fieldcapture.core.glasses.RegistrationStatus
import com.fieldcapture.core.glasses.SessionPhase
import com.fieldcapture.glasses.MockGlassesController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PhotoResult(
    val bitmap: Bitmap,
    val width: Int,
    val height: Int,
    val jpegBytes: Int,
    val latencyMs: Long,
)

data class DeviceUiState(
    val useMock: Boolean = true,
    val registration: RegistrationStatus = RegistrationStatus.UNAVAILABLE,
    val availability: DeviceAvailability = DeviceAvailability.NoDevice,
    val session: GlassesSessionStatus = GlassesSessionStatus.Idle,
    val mock: MockGlassesController.State = MockGlassesController.State(),
    val lastPhoto: PhotoResult? = null,
    val isCapturing: Boolean = false,
    val log: List<String> = emptyList(),
)

/** Device Connection screen: Phase 2 proof that DAT + Mock Device Kit work end to end. */
class DeviceViewModel(private val container: AppContainer) : ViewModel() {
  private val glasses = container.glasses
  private val local = MutableStateFlow(DeviceUiState(useMock = container.useMockGlasses))

  val uiState: StateFlow<DeviceUiState> =
      combine(
              local,
              glasses.registration,
              glasses.availability,
              glasses.session,
              container.mockGlasses.state,
          ) { base, registration, availability, session, mock ->
            base.copy(
                registration = registration,
                availability = availability,
                session = session,
                mock = mock,
            )
          }
          .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), local.value)

  /** Grayscale preview, throttled: the preview is a sanity check, not the capture path. */
  @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
  val preview: StateFlow<Bitmap?> =
      glasses.session
          .map { it.phase == SessionPhase.STREAMING }
          .flatMapLatest { streaming ->
            if (streaming) glasses.frames.sample(PREVIEW_INTERVAL_MS).map { it.toBitmap() }
            else flowOf(null)
          }
          .flowOn(Dispatchers.Default)
          .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

  init {
    viewModelScope.launch {
      glasses.session.collect { status ->
        addLog("session ${status.phase}" + (status.stopReason?.let { " ($it)" } ?: "") +
            (status.detail?.let { ": $it" } ?: ""))
      }
    }
    viewModelScope.launch {
      glasses.events.collect { event ->
        when (event) {
          is GlassesEvent.Warning -> addLog("warning: ${event.message}")
          is GlassesEvent.Error -> addLog("error: ${event.message}")
        }
      }
    }
  }

  fun pairMockGlasses() = container.mockGlasses.pairAndWear()

  fun mock(): MockGlassesController = container.mockGlasses

  suspend fun isCameraPermitted(): Boolean = glasses.isCameraPermitted()

  fun startSession() = glasses.startSession()

  fun pause() = glasses.pause()

  fun resume() = glasses.resume()

  fun stop() = glasses.stop()

  fun capturePhoto() {
    if (local.value.isCapturing) return
    local.update { it.copy(isCapturing = true) }
    viewModelScope.launch {
      val started = SystemClock.elapsedRealtime()
      glasses
          .capturePhoto()
          .onSuccess { photo ->
            val latency = SystemClock.elapsedRealtime() - started
            val bitmap =
                withContext(Dispatchers.Default) {
                  BitmapFactory.decodeByteArray(photo.jpeg, 0, photo.jpeg.size)
                }
            local.update {
              it.copy(
                  lastPhoto = PhotoResult(bitmap, photo.width, photo.height, photo.jpeg.size, latency),
              )
            }
            addLog("photo ${photo.width}x${photo.height}, ${photo.jpeg.size / 1024} KB in ${latency} ms")
          }
          .onFailure { addLog("photo failed: ${it.message}") }
      local.update { it.copy(isCapturing = false) }
    }
  }

  fun addLog(line: String) {
    local.update { it.copy(log = (listOf(line) + it.log).take(MAX_LOG)) }
  }

  private fun LumaFrame.toBitmap(): Bitmap {
    val pixels = IntArray(width * height)
    for (i in pixels.indices) {
      val y = luma[i].toInt() and 0xFF
      pixels[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
  }

  private companion object {
    const val PREVIEW_INTERVAL_MS = 125L
    const val MAX_LOG = 30
  }
}
