package com.fieldcapture.app.voice

import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log
import com.fieldcapture.app.capture.CaptureCoordinator
import com.fieldcapture.app.capture.CaptureTrigger
import com.fieldcapture.app.data.CaptureDao
import com.fieldcapture.app.data.VoiceEventEntity
import com.fieldcapture.app.session.Announcer
import com.fieldcapture.app.session.WalkthroughController
import com.fieldcapture.core.voice.CommandParser
import com.fieldcapture.core.voice.CommandPolicy
import com.fieldcapture.core.voice.SpeechSource
import com.fieldcapture.core.voice.Transcript
import com.fieldcapture.core.voice.VoiceAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Last thing the microphone heard, for the session screen. */
data class Heard(val text: String, val command: String?, val outcome: String?, val at: Long, val partial: Boolean = false)

/**
 * Speech in, actions out: transcript -> [CommandParser] -> [CommandPolicy] -> walk-through,
 * capture coordinator or a spoken reply. Final transcripts are handled one at a time in arrival
 * order. Photo captures run in the background, so "pause" is never stuck behind a slow photo.
 */
class VoiceRouter(
    private val scope: CoroutineScope,
    sources: List<SpeechSource>,
    private val walkthrough: WalkthroughController,
    private val captures: CaptureCoordinator,
    private val dao: CaptureDao,
    private val announcer: Announcer,
    private val canStartWalkthrough: suspend () -> Boolean,
    private val ack: () -> Unit = Earcon::ack,
    private val clock: () -> Long = System::currentTimeMillis,
) {
  private val _lastHeard = MutableStateFlow<Heard?>(null)
  val lastHeard: StateFlow<Heard?> = _lastHeard.asStateFlow()

  private val _ignored = MutableStateFlow(0)
  /** Final transcripts that weren't commands (conversation, noise). Counted, never stored. */
  val ignored: StateFlow<Int> = _ignored.asStateFlow()

  private val finals = Channel<Transcript>(Channel.UNLIMITED)

  init {
    sources.forEach { source ->
      scope.launch {
        source.transcripts.collect { transcript ->
          if (transcript.isFinal) finals.trySend(transcript)
          else _lastHeard.value = Heard(transcript.text, null, null, clock(), partial = true)
        }
      }
    }
    scope.launch { for (transcript in finals) handle(transcript) }
  }

  private suspend fun handle(transcript: Transcript) {
    val commandAt = clock()
    val parsed = CommandParser.parseBest(transcript.alternatives)
    if (parsed == null) {
      _ignored.value++
      _lastHeard.value = Heard(transcript.text, null, null, commandAt)
      return
    }
    val (command, index) = parsed
    val text = transcript.alternatives[index]
    val confidence = transcript.confidences.getOrNull(index)
    val action = CommandPolicy.decide(command, walkthrough.state.value, captures.lastRoom())
    val trigger = CaptureTrigger(text, confidence, commandAt)
    val outcome = execute(action, trigger)
    Log.i(TAG, "\"$text\" -> $command -> $outcome")
    _lastHeard.value = Heard(text, command.javaClass.simpleName, outcome, commandAt)

    val walkthroughId = walkthrough.ids.value?.walkthroughId
    withContext(Dispatchers.IO) {
      dao.insertVoiceEvent(
          VoiceEventEntity(
              walkthroughId = walkthroughId,
              at = commandAt,
              transcript = text,
              alternatives = transcript.alternatives.joinToString("\n"),
              confidence = confidence,
              alternativeIndex = index,
              command = command.toString(),
              outcome = outcome,
              source = transcript.source,
          ),
      )
    }
  }

  private suspend fun execute(action: VoiceAction?, trigger: CaptureTrigger): String =
      when (action) {
        null -> "ignored (redundant)"
        VoiceAction.Start ->
            if (canStartWalkthrough()) {
              walkthrough.start()
              "start"
            } else {
              announcer.say("Open FieldCapture on the phone once to allow camera access.")
              "start refused: no camera permission"
            }
        VoiceAction.Pause -> "pause".also { walkthrough.pause() }
        VoiceAction.Resume -> "resume".also { walkthrough.resume() }
        VoiceAction.End -> "end".also { walkthrough.stop() }
        is VoiceAction.Capture -> {
          ack() // instant "heard you"; the spoken confirmation comes once the photo is saved
          scope.launch { captures.capturePhoto(action.kind, action.room, action.surface, action.roomInferred, trigger) }
          "capture ${action.kind}"
        }
        VoiceAction.Retake -> {
          ack()
          scope.launch { captures.retakeLast(trigger) }
          "retake"
        }
        is VoiceAction.SaveNote -> {
          captures.saveNote(action.text, action.room, action.roomInferred, trigger)
          "note"
        }
        is VoiceAction.Say -> "said: ${action.message}".also { announcer.say(action.message) }
      }

  private companion object {
    const val TAG = "FieldCapture:Voice"
  }
}

/** Short acknowledgement tone: faster than speech, and doesn't trigger the microphone mute. */
object Earcon {
  private val tone by lazy { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70) }

  fun ack() {
    try {
      tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
    } catch (e: RuntimeException) {
      Log.w("FieldCapture:Voice", "Earcon failed", e)
    }
  }
}
