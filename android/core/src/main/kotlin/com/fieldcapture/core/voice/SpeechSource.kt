package com.fieldcapture.core.voice

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Anything that turns speech into text: the phone's recognizer today; on real glasses an HFP
 * microphone route or DAT's (experimental) on-glasses ASR. Command parsing never sees which.
 */
interface SpeechSource {
  val transcripts: Flow<Transcript>
  val status: StateFlow<ListenStatus>

  fun start()

  fun stop()

  /** Stop listening while the app is talking, so it doesn't hear itself. */
  fun setMuted(muted: Boolean)
}

/** One recognizer result: n-best [alternatives], best first. */
data class Transcript(
    val alternatives: List<String>,
    /** Per-alternative confidence in 0..1 where the engine reports it, else empty. */
    val confidences: List<Float>,
    val isFinal: Boolean,
    val source: String,
) {
  val text: String
    get() = alternatives.firstOrNull().orEmpty()
}

enum class ListenStatus { OFF, LISTENING, HEARING, MUTED, RETRYING, UNAVAILABLE }
