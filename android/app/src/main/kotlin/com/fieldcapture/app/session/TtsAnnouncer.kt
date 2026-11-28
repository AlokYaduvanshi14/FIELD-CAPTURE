package com.fieldcapture.app.session

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.UUID

/**
 * Speaks status changes. On real glasses, audio routes to the glasses' open-ear speakers over
 * Bluetooth A2DP once they're connected; with Mock Device Kit it plays on the phone.
 * Messages queue instead of interrupting, so a drop announcement is never cut off by the
 * reconnect announcement that follows it.
 */
class TtsAnnouncer(context: Context) : Announcer, TextToSpeech.OnInitListener {
  private val tts = TextToSpeech(context.applicationContext, this)
  private var ready = false
  private val pending = mutableListOf<String>()

  override fun onInit(status: Int) {
    if (status != TextToSpeech.SUCCESS) {
      Log.e(TAG, "TextToSpeech init failed: $status")
      return
    }
    ready = true
    pending.forEach(::speak)
    pending.clear()
  }

  override fun say(message: String) {
    if (ready) speak(message) else pending += message
  }

  private fun speak(message: String) {
    tts.speak(message, TextToSpeech.QUEUE_ADD, null, UUID.randomUUID().toString())
  }

  private companion object {
    const val TAG = "FieldCapture:TTS"
  }
}
