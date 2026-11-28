package com.fieldcapture.app.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.fieldcapture.core.voice.ListenStatus
import com.fieldcapture.core.voice.SpeechSource
import com.fieldcapture.core.voice.Transcript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Continuous command listening on the phone microphone with Android's [SpeechRecognizer].
 *
 * Why the phone mic: Mock Device Kit can't inject audio, the glasses mic reaches phones over
 * Bluetooth HFP rather than through DAT, and DAT's own audio/ASR modules are experimental and can't
 * be published. See docs/decisions.md.
 *
 * Android's recognizer is one-shot: it stops after each utterance or silence timeout. This class
 * restarts it in a loop, preferring the on-device engine so it keeps working with no signal, and
 * falling back to the default engine if the on-device language model isn't installed.
 * All methods must be called on the main thread (SpeechRecognizer requirement).
 */
class AndroidSpeechSource(private val context: Context, private val scope: CoroutineScope) : SpeechSource {

  private val _transcripts =
      MutableSharedFlow<Transcript>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  override val transcripts: Flow<Transcript> = _transcripts.asSharedFlow()

  private val _status = MutableStateFlow(ListenStatus.OFF)
  override val status: StateFlow<ListenStatus> = _status.asStateFlow()

  /** For the diagnostics screen and the voice evaluation. */
  data class Stats(
      val onDevice: Boolean = false,
      /** On-device engine exists but has no English model: voice needs signal until installed. */
      val offlineModelMissing: Boolean = false,
      val sessions: Int = 0,
      val results: Int = 0,
      val errors: Map<String, Int> = emptyMap(),
  )

  private val _stats = MutableStateFlow(Stats())
  val stats: StateFlow<Stats> = _stats.asStateFlow()

  private var recognizer: SpeechRecognizer? = null
  private var useOnDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
  private var wanted = false
  private var muted = false
  private var restartJob: Job? = null

  override fun start() {
    if (wanted) return
    wanted = true
    if (!SpeechRecognizer.isRecognitionAvailable(context) && !useOnDevice) {
      Log.e(TAG, "No speech recognition service on this device")
      _status.value = ListenStatus.UNAVAILABLE
      return
    }
    Log.i(TAG, "Starting continuous listening (on-device=$useOnDevice)")
    listenNow()
  }

  override fun stop() {
    wanted = false
    restartJob?.cancel()
    recognizer?.destroy()
    recognizer = null
    _status.value = ListenStatus.OFF
  }

  override fun setMuted(muted: Boolean) {
    if (this.muted == muted) return
    this.muted = muted
    if (muted) {
      restartJob?.cancel()
      recognizer?.cancel()
      if (wanted) _status.value = ListenStatus.MUTED
    } else if (wanted) {
      scheduleRestart(AFTER_TTS_DELAY_MS) // let the speaker's tail and room echo die down
    }
  }

  private fun listenNow() {
    if (!wanted || muted) return
    val engine = recognizer ?: createRecognizer().also { recognizer = it }
    _stats.value = _stats.value.copy(sessions = _stats.value.sessions + 1, onDevice = useOnDevice)
    engine.startListening(recognizerIntent())
    _status.value = ListenStatus.LISTENING
  }

  private fun createRecognizer(): SpeechRecognizer {
    val engine =
        if (useOnDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        else SpeechRecognizer.createSpeechRecognizer(context)
    engine.setRecognitionListener(listener)
    return engine
  }

  private fun recognizerIntent() =
      Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        // Notes can be a full sentence; don't cut the speaker off at a short pause.
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_200L)
      }

  private fun scheduleRestart(delayMs: Long) {
    restartJob?.cancel()
    restartJob = scope.launch {
      delay(delayMs)
      listenNow()
    }
  }

  private fun emit(results: Bundle?, isFinal: Boolean) {
    val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().filter { it.isNotBlank() }
    if (texts.isEmpty()) return
    val confidences = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.toList().orEmpty()
    _transcripts.tryEmit(Transcript(texts, confidences, isFinal, if (useOnDevice) "android-on-device" else "android-default"))
  }

  private val listener =
      object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
          _status.value = ListenStatus.LISTENING
        }

        override fun onBeginningOfSpeech() {
          _status.value = ListenStatus.HEARING
        }

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() = Unit

        override fun onPartialResults(partialResults: Bundle?) = emit(partialResults, isFinal = false)

        override fun onResults(results: Bundle?) {
          _stats.value = _stats.value.copy(results = _stats.value.results + 1)
          emit(results, isFinal = true)
          scheduleRestart(0)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
          val name = errorName(error)
          _stats.value = _stats.value.copy(errors = _stats.value.errors + (name to (_stats.value.errors[name] ?: 0) + 1))
          if (muted || !wanted) return
          when (error) {
            // Normal in continuous listening: nobody spoke, or it wasn't speech.
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRestart(0)
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_CLIENT -> {
              recognizer?.destroy()
              recognizer = null
              scheduleRestart(300)
            }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> fallBackFromOnDevice(name)
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
              Log.e(TAG, "Microphone permission missing")
              _status.value = ListenStatus.UNAVAILABLE
              wanted = false
            }
            else -> {
              // Network/server errors (default engine with no signal), audio errors.
              Log.w(TAG, "Recognizer error $name; retrying")
              _status.value = ListenStatus.RETRYING
              recognizer?.destroy()
              recognizer = null
              scheduleRestart(RETRY_DELAY_MS)
            }
          }
        }
      }

  private fun fallBackFromOnDevice(reason: String) {
    if (!useOnDevice) {
      _status.value = ListenStatus.RETRYING
      scheduleRestart(RETRY_DELAY_MS)
      return
    }
    Log.w(TAG, "On-device recognition unavailable ($reason); falling back to default engine")
    // Deliberately no SpeechRecognizer.triggerModelDownload(): on a Redmi 10 / Android 13 it
    // crashes the whole process with an NPE inside the framework's Handler (the recognition
    // service has already disconnected after LANGUAGE_UNAVAILABLE), where we can't catch it.
    // Instead the UI tells the technician to install offline English (see offlineModelMissing).
    recognizer?.destroy()
    recognizer = null
    useOnDevice = false
    _stats.value = _stats.value.copy(onDevice = false, offlineModelMissing = true)
    scheduleRestart(0)
  }

  private fun errorName(code: Int): String =
      when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
        SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
        SpeechRecognizer.ERROR_SERVER -> "SERVER"
        SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "NO_PERMISSION"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "SERVER_DISCONNECTED"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "LANGUAGE_NOT_SUPPORTED"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "LANGUAGE_UNAVAILABLE"
        else -> "ERROR_$code"
      }

  private companion object {
    const val TAG = "FieldCapture:Speech"
    const val AFTER_TTS_DELAY_MS = 350L
    const val RETRY_DELAY_MS = 2_000L
  }
}

/** Typed or scripted transcripts: the debug panel and instrumented tests. */
class InjectedSpeechSource : SpeechSource {
  private val _transcripts = MutableSharedFlow<Transcript>(extraBufferCapacity = 16)
  override val transcripts: Flow<Transcript> = _transcripts.asSharedFlow()
  override val status: StateFlow<ListenStatus> = MutableStateFlow(ListenStatus.LISTENING)

  override fun start() = Unit

  override fun stop() = Unit

  override fun setMuted(muted: Boolean) = Unit

  fun say(text: String) {
    _transcripts.tryEmit(Transcript(listOf(text), emptyList(), isFinal = true, source = "typed"))
  }
}
