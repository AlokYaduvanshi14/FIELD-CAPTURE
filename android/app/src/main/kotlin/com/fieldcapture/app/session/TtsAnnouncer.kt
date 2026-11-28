package com.fieldcapture.app.session

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Speaks status changes. On real glasses, audio routes to the glasses' open-ear speakers over
 * Bluetooth A2DP once they're connected; with Mock Device Kit it plays on the phone.
 * Messages queue instead of interrupting, so a drop announcement is never cut off by the
 * reconnect announcement that follows it. [speaking] lets the microphone mute itself, so the app
 * never hears (and obeys) its own "say resume to continue".
 */
class TtsAnnouncer(context: Context) : Announcer, TextToSpeech.OnInitListener {
  private val tts = TextToSpeech(context.applicationContext, this)
  private var ready = false
  private val pending = mutableListOf<String>()
  private val inFlight = AtomicInteger(0)

  private val _speaking = MutableStateFlow(false)
  val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

  override fun onInit(status: Int) {
    if (status != TextToSpeech.SUCCESS) {
      Log.e(TAG, "TextToSpeech init failed: $status")
      return
    }
    tts.setOnUtteranceProgressListener(
        object : UtteranceProgressListener() {
          override fun onStart(utteranceId: String?) = Unit

          override fun onDone(utteranceId: String?) = finished()

          @Suppress("OVERRIDE_DEPRECATION") // still called on older engines
          override fun onError(utteranceId: String?) = finished()

          override fun onError(utteranceId: String?, errorCode: Int) = finished()
        },
    )
    ready = true
    pending.forEach(::speak)
    pending.clear()
  }

  override fun say(message: String) {
    if (ready) speak(message) else pending += message
  }

  private fun speak(message: String) {
    // Mark speaking before the engine starts, so the mic is muted for the whole utterance.
    inFlight.incrementAndGet()
    _speaking.value = true
    val result = tts.speak(message, TextToSpeech.QUEUE_ADD, null, UUID.randomUUID().toString())
    if (result != TextToSpeech.SUCCESS) finished()
  }

  private fun finished() {
    if (inFlight.decrementAndGet() <= 0) {
      inFlight.set(0)
      _speaking.value = false
    }
  }

  private companion object {
    const val TAG = "FieldCapture:TTS"
  }
}
