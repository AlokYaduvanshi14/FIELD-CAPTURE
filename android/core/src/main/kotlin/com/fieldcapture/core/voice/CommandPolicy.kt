package com.fieldcapture.core.voice

import com.fieldcapture.core.session.WalkPhase
import com.fieldcapture.core.session.WalkState

enum class CaptureKind { NAMEPLATE, DAMAGE, NOTE }

/** What the app should do with a command, given where the walk-through is. */
sealed interface VoiceAction {
  data class Capture(
      val kind: CaptureKind,
      val room: String?,
      val surface: String?,
      /** True when [room] wasn't spoken and was carried over from the previous capture. */
      val roomInferred: Boolean,
  ) : VoiceAction

  data class SaveNote(val text: String, val room: String?, val roomInferred: Boolean) : VoiceAction

  data object Start : VoiceAction

  data object Pause : VoiceAction

  data object Resume : VoiceAction

  data object End : VoiceAction

  data object Retake : VoiceAction

  /** Tell the technician why nothing happened, and what to say instead. */
  data class Say(val message: String) : VoiceAction
}

/**
 * Decides what a recognised command does in the current walk-through state. Pure, so it is unit
 * tested alongside the state machine.
 *
 * Principles: notes need no camera and are accepted whenever the walk-through is open and not
 * paused, including while the glasses are reconnecting. Photos are never queued for later: a
 * delayed photo would show the wrong thing. A refusal always says what to do next.
 */
object CommandPolicy {

  fun decide(command: VoiceCommand, walk: WalkState, lastRoom: String?): VoiceAction? {
    if (!walk.isOpen) {
      return when (command) {
        VoiceCommand.StartWalkthrough -> VoiceAction.Start
        is VoiceCommand.CaptureDamage,
        VoiceCommand.CaptureNameplate,
        is VoiceCommand.Note,
        VoiceCommand.IncompleteCapture -> VoiceAction.Say(Replies.NO_WALKTHROUGH)
        else -> null
      }
    }

    if (walk.phase == WalkPhase.PAUSED || walk.phase == WalkPhase.SUSPENDED) {
      return when (command) {
        VoiceCommand.Resume -> VoiceAction.Resume
        VoiceCommand.EndWalkthrough -> VoiceAction.End
        VoiceCommand.Pause -> null
        VoiceCommand.StartWalkthrough -> VoiceAction.Say(Replies.ALREADY_OPEN)
        else -> VoiceAction.Say(Replies.PAUSED)
      }
    }

    return when (command) {
      VoiceCommand.CaptureNameplate ->
          if (walk.canCapturePhoto) VoiceAction.Capture(CaptureKind.NAMEPLATE, lastRoom, null, roomInferred = lastRoom != null)
          else VoiceAction.Say(Replies.NO_CAMERA)
      is VoiceCommand.CaptureDamage -> {
        if (!walk.canCapturePhoto) return VoiceAction.Say(Replies.NO_CAMERA)
        val room = command.room ?: lastRoom
        VoiceAction.Capture(CaptureKind.DAMAGE, room, command.surface, roomInferred = command.room == null && room != null)
      }
      is VoiceCommand.Note -> {
        val text = command.text.trim()
        if (text.isEmpty()) return VoiceAction.Say(Replies.EMPTY_NOTE)
        val spokenRoom = LocationParser.findRoom(CommandParser.normalize(text))
        val room = spokenRoom ?: lastRoom
        VoiceAction.SaveNote(text, room, roomInferred = spokenRoom == null && room != null)
      }
      VoiceCommand.IncompleteCapture -> VoiceAction.Say(Replies.CAPTURE_HINT)
      VoiceCommand.Pause -> VoiceAction.Pause
      VoiceCommand.Resume -> null
      VoiceCommand.EndWalkthrough -> VoiceAction.End
      VoiceCommand.StartWalkthrough -> VoiceAction.Say(Replies.ALREADY_OPEN)
      VoiceCommand.Retake -> if (walk.canCapturePhoto) VoiceAction.Retake else VoiceAction.Say(Replies.NO_CAMERA)
    }
  }
}

object Replies {
  const val NO_WALKTHROUGH = "No walk-through open. Say start walk-through."
  const val ALREADY_OPEN = "A walk-through is already open."
  const val PAUSED = "Paused. Say resume to continue."
  const val NO_CAMERA = "Glasses not connected. Photo not taken. Notes still work."
  const val EMPTY_NOTE = "That note was empty. Say note, then what you see."
  const val CAPTURE_HINT = "Say capture nameplate, or capture damage with the room and surface."
}
