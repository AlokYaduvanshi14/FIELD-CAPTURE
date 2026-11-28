package com.fieldcapture.app.ui

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fieldcapture.app.AppContainer
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.data.SessionEventEntity
import com.fieldcapture.app.voice.Heard
import com.fieldcapture.core.voice.ListenStatus
import com.fieldcapture.app.data.WalkthroughSummary
import com.fieldcapture.app.session.WalkthroughController
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.session.WalkPhase
import com.fieldcapture.core.session.WalkState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn

/** Home and Active Session screens: everything about the current and past walk-throughs. */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class SessionViewModel(container: AppContainer) : ViewModel() {
  private val controller = container.walkthrough
  private val dao = container.database.sessionDao()
  private val glasses = container.glasses
  private val captureDao = container.database.captureDao()

  val listenStatus: StateFlow<ListenStatus> = container.speech.status
  val speechStats = container.speech.stats
  val lastHeard: StateFlow<Heard?> = container.voice.lastHeard
  val captureBusy: StateFlow<Boolean> = container.captures.busy

  val captures: StateFlow<List<CaptureEntity>> =
      controller.ids
          .flatMapLatest { ids -> if (ids == null) flowOf(emptyList()) else captureDao.forWalkthrough(ids.walkthroughId) }
          .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

  val walk: StateFlow<WalkState> = controller.state
  val ids: StateFlow<WalkthroughController.Ids?> = controller.ids
  val lastAnnouncement: StateFlow<String?> = controller.lastAnnouncement
  val availability: StateFlow<DeviceAvailability> = glasses.availability

  val journal: StateFlow<List<SessionEventEntity>> =
      controller.ids
          .flatMapLatest { ids -> if (ids == null) flowOf(emptyList()) else dao.recentEvents(ids.walkthroughId, 25) }
          .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

  val recent: StateFlow<List<WalkthroughSummary>> =
      dao.recentWalkthroughs(20).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

  val preview: StateFlow<Bitmap?> =
      controller.state
          .map { it.phase == WalkPhase.ACTIVE }
          .flatMapLatest { active ->
            if (active) glasses.frames.sample(PREVIEW_INTERVAL_MS).map { it.toBitmap() } else flowOf(null)
          }
          .flowOn(Dispatchers.Default)
          .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

  fun pause() = controller.pause()

  fun resume() = controller.resume()

  fun stop() = controller.stop()

  private companion object {
    const val PREVIEW_INTERVAL_MS = 150L
  }
}
