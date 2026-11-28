package com.fieldcapture.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fieldcapture.app.AppContainer
import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.data.OutboxEntity
import com.fieldcapture.app.data.SyncCounts
import com.fieldcapture.app.data.VoiceEventEntity
import com.fieldcapture.app.sync.SyncEngine
import com.fieldcapture.app.voice.AndroidSpeechSource
import com.fieldcapture.core.quality.QualityThresholds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Capture history, job records, sync and diagnostics. */
class InsightsViewModel(private val container: AppContainer) : ViewModel() {
  private val captureDao = container.database.captureDao()
  private val outboxDao = container.database.outboxDao()
  private val sync = container.sync

  val captures: StateFlow<List<CaptureEntity>> =
      captureDao.recent(100).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

  /** Outbox state per capture id ("PENDING"/"DONE"/"FAILED"). */
  val captureSync: StateFlow<Map<String, OutboxEntity>> =
      outboxDao.recent(500)
          .map { items -> items.filter { it.kind == "CAPTURE" }.associateBy { it.refId } }
          .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

  val outbox: StateFlow<List<OutboxEntity>> = outboxDao.recent(40).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

  val counts: StateFlow<SyncCounts?> = outboxDao.counts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

  val online: StateFlow<Boolean> = container.network.online
  val syncRunning: StateFlow<Boolean> = sync.running
  val lastReport: StateFlow<SyncEngine.Report?> = sync.lastReport
  val speechStats: StateFlow<AndroidSpeechSource.Stats> = container.speech.stats
  val ignoredUtterances: StateFlow<Int> = container.voice.ignored
  val voiceEvents: StateFlow<List<VoiceEventEntity>> =
      captureDao.recentVoiceEvents(200).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
  val thresholds: QualityThresholds = container.qualityThresholds

  private val _backendStatus = MutableStateFlow<String?>(null)
  val backendStatus: StateFlow<String?> = _backendStatus.asStateFlow()

  private val _record = MutableStateFlow<RecordState>(RecordState.None)
  val record: StateFlow<RecordState> = _record.asStateFlow()

  var backendUrl: String
    get() = container.syncSettings.baseUrl
    set(value) {
      container.syncSettings.baseUrl = value
    }

  var backendToken: String
    get() = container.syncSettings.token
    set(value) {
      container.syncSettings.token = value
    }

  fun syncNow() {
    viewModelScope.launch { sync.runOnce() }
  }

  fun testBackend() {
    viewModelScope.launch {
      _backendStatus.value = "Checking…"
      val health = withContext(Dispatchers.IO) { container.backend.health() }
      val metrics = withContext(Dispatchers.IO) { container.backend.getMetrics() }
      _backendStatus.value =
          when {
            health.code == 200 -> "OK in ${health.elapsedMs} ms · ${health.body}\nMetrics: ${metrics.body ?: metrics.code ?: metrics.ioError}"
            health.code != null -> "HTTP ${health.code}: ${health.body?.take(120)}"
            else -> "Unreachable: ${health.ioError}"
          }
    }
  }

  /** Shows the cached record immediately (offline), then refreshes from the back office. */
  fun loadRecord(jobId: String) {
    viewModelScope.launch {
      val cached = withContext(Dispatchers.IO) { sync.cachedRecord(jobId) }
      _record.value = cached?.let { parse(jobId, it, fromCache = true) } ?: RecordState.Loading(jobId)
      val fresh = sync.refreshRecord(jobId)
      _record.value =
          when {
            fresh != null -> parse(jobId, fresh, fromCache = false)
            cached != null -> (parse(jobId, cached, fromCache = true) as? RecordState.Loaded)?.copy(note = "Offline: showing the last synced copy") ?: RecordState.None
            else -> RecordState.Unavailable(jobId, "Not synced yet. The record appears once the walk-through has uploaded.")
          }
    }
  }

  fun closeRecord() {
    _record.value = RecordState.None
  }

  suspend fun thumbnail(path: String): Bitmap? =
      withContext(Dispatchers.IO) {
        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
        BitmapFactory.decodeFile(path, opts)
      }

  private fun parse(jobId: String, text: String, fromCache: Boolean): RecordState =
      try {
        RecordState.Loaded(jobId, Json.parseToJsonElement(text).jsonObject, text, if (fromCache) "Cached copy" else null)
      } catch (e: Exception) {
        RecordState.Unavailable(jobId, "Record unreadable: ${e.message}")
      }
}

sealed interface RecordState {
  data object None : RecordState

  data class Loading(val jobId: String) : RecordState

  data class Loaded(val jobId: String, val json: JsonObject, val raw: String, val note: String?) : RecordState

  data class Unavailable(val jobId: String, val reason: String) : RecordState
}
