package com.fieldcapture.core.voice

import com.fieldcapture.core.session.WalkPhase
import com.fieldcapture.core.session.WalkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommandPolicyTest {
  private fun walk(phase: WalkPhase) = WalkState(phase = phase)

  private val active = walk(WalkPhase.ACTIVE)

  @Test
  fun damageCaptureCarriesTheLastRoomWhenNotSpoken() {
    assertEquals(
        VoiceAction.Capture(CaptureKind.DAMAGE, "kitchen", "north wall", roomInferred = true),
        CommandPolicy.decide(VoiceCommand.CaptureDamage(null, "north wall"), active, lastRoom = "kitchen"),
    )
    assertEquals(
        VoiceAction.Capture(CaptureKind.DAMAGE, "bathroom", "floor", roomInferred = false),
        CommandPolicy.decide(VoiceCommand.CaptureDamage("bathroom", "floor"), active, lastRoom = "kitchen"),
    )
    assertEquals(
        VoiceAction.Capture(CaptureKind.DAMAGE, null, null, roomInferred = false),
        CommandPolicy.decide(VoiceCommand.CaptureDamage(null, null), active, lastRoom = null),
    )
  }

  @Test
  fun nameplateTakesTheCurrentRoomAsContext() {
    assertEquals(
        VoiceAction.Capture(CaptureKind.NAMEPLATE, "laundry room", null, roomInferred = true),
        CommandPolicy.decide(VoiceCommand.CaptureNameplate, active, lastRoom = "laundry room"),
    )
  }

  @Test
  fun photosAreRefusedNotQueuedWhileGlassesAreAway() {
    for (phase in listOf(WalkPhase.CONNECTING, WalkPhase.RECONNECTING)) {
      assertEquals(VoiceAction.Say(Replies.NO_CAMERA), CommandPolicy.decide(VoiceCommand.CaptureNameplate, walk(phase), null))
      assertEquals(VoiceAction.Say(Replies.NO_CAMERA), CommandPolicy.decide(VoiceCommand.CaptureDamage("kitchen", "wall"), walk(phase), null))
    }
  }

  @Test
  fun notesWorkWhileReconnecting() {
    assertEquals(
        VoiceAction.SaveNote("subfloor soft by the cabinet", "kitchen", roomInferred = true),
        CommandPolicy.decide(VoiceCommand.Note("subfloor soft by the cabinet"), walk(WalkPhase.RECONNECTING), "kitchen"),
    )
  }

  @Test
  fun roomSpokenInsideANoteBeatsContext() {
    assertEquals(
        VoiceAction.SaveNote("bathroom fan not vented", "bathroom", roomInferred = false),
        CommandPolicy.decide(VoiceCommand.Note("bathroom fan not vented"), active, "kitchen"),
    )
  }

  @Test
  fun emptyNoteGetsAPrompt() {
    assertEquals(VoiceAction.Say(Replies.EMPTY_NOTE), CommandPolicy.decide(VoiceCommand.Note("  "), active, null))
  }

  @Test
  fun pausedWalkOnlyAcceptsResumeAndEnd() {
    val paused = walk(WalkPhase.PAUSED)
    assertEquals(VoiceAction.Resume, CommandPolicy.decide(VoiceCommand.Resume, paused, null))
    assertEquals(VoiceAction.End, CommandPolicy.decide(VoiceCommand.EndWalkthrough, paused, null))
    assertEquals(VoiceAction.Say(Replies.PAUSED), CommandPolicy.decide(VoiceCommand.Note("x"), paused, null))
    assertEquals(VoiceAction.Say(Replies.PAUSED), CommandPolicy.decide(VoiceCommand.CaptureNameplate, paused, null))
    assertEquals(VoiceAction.Resume, CommandPolicy.decide(VoiceCommand.Resume, walk(WalkPhase.SUSPENDED), null))
  }

  @Test
  fun noWalkthroughOpen() {
    for (phase in listOf(WalkPhase.IDLE, WalkPhase.STOPPED)) {
      assertEquals(VoiceAction.Start, CommandPolicy.decide(VoiceCommand.StartWalkthrough, walk(phase), null))
      assertEquals(VoiceAction.Say(Replies.NO_WALKTHROUGH), CommandPolicy.decide(VoiceCommand.CaptureNameplate, walk(phase), null))
      assertNull(CommandPolicy.decide(VoiceCommand.Pause, walk(phase), null))
    }
  }

  @Test
  fun redundantCommandsAreSilent() {
    assertNull(CommandPolicy.decide(VoiceCommand.Resume, active, null))
    assertNull(CommandPolicy.decide(VoiceCommand.Pause, walk(WalkPhase.PAUSED), null))
    assertEquals(VoiceAction.Say(Replies.ALREADY_OPEN), CommandPolicy.decide(VoiceCommand.StartWalkthrough, active, null))
  }
}
