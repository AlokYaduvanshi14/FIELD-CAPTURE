package com.fieldcapture.core.voice

import com.fieldcapture.core.voice.VoiceCommand.CaptureDamage
import com.fieldcapture.core.voice.VoiceCommand.CaptureNameplate
import com.fieldcapture.core.voice.VoiceCommand.EndWalkthrough
import com.fieldcapture.core.voice.VoiceCommand.IncompleteCapture
import com.fieldcapture.core.voice.VoiceCommand.Note
import com.fieldcapture.core.voice.VoiceCommand.Pause
import com.fieldcapture.core.voice.VoiceCommand.Resume
import com.fieldcapture.core.voice.VoiceCommand.Retake
import com.fieldcapture.core.voice.VoiceCommand.StartWalkthrough
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Utterances as a speech recognizer actually returns them: lower/upper case, punctuation or none,
 * fillers, misheard words. Each row is (transcript, expected command or null).
 */
class CommandParserTest {

  private fun check(cases: List<Pair<String, VoiceCommand?>>) {
    val failures =
        cases.mapNotNull { (text, expected) ->
          val actual = CommandParser.parse(text)
          if (actual == expected) null else "\"$text\"\n    expected $expected\n    actual   $actual"
        }
    assertEquals("Mismatches:\n" + failures.joinToString("\n"), 0, failures.size)
  }

  @Test
  fun nameplate() =
      check(
          listOf(
              "capture nameplate" to CaptureNameplate,
              "Capture nameplate." to CaptureNameplate,
              "capture name plate" to CaptureNameplate,
              "Capture the name plate" to CaptureNameplate,
              "capture a nameplate" to CaptureNameplate,
              "um capture nameplate" to CaptureNameplate,
              "okay, capture nameplate please" to CaptureNameplate,
              "captured nameplate" to CaptureNameplate,
              "capture name-plate" to CaptureNameplate,
              "CAPTURE NAMEPLATE" to CaptureNameplate,
              "capture data plate" to CaptureNameplate,
              "capture rating plate" to CaptureNameplate,
              "capture the label" to CaptureNameplate,
              "capsure nameplate" to CaptureNameplate,
          ),
      )

  @Test
  fun damageWithRoomAndSurface() =
      check(
          listOf(
              "capture damage kitchen north wall" to CaptureDamage("kitchen", "north wall"),
              "capture damage, kitchen, north wall" to CaptureDamage("kitchen", "north wall"),
              "Capture damage in the kitchen on the north wall." to CaptureDamage("kitchen", "north wall"),
              "capture damage north wall kitchen" to CaptureDamage("kitchen", "north wall"),
              "capture damage kitchen wall north" to CaptureDamage("kitchen", "north wall"),
              "capture damage master bedroom ceiling" to CaptureDamage("master bedroom", "ceiling"),
              "capture damage bathroom floor" to CaptureDamage("bathroom", "floor"),
              "capture damage living room east wall" to CaptureDamage("living room", "east wall"),
              "capture damage basement subfloor" to CaptureDamage("basement", "subfloor"),
              "capture damage bedroom 2 south wall" to CaptureDamage("bedroom 2", "south wall"),
              "capture damage bedroom two south wall" to CaptureDamage("bedroom 2", "south wall"),
              "capture damage bedroom to south wall" to CaptureDamage("bedroom 2", "south wall"),
              "capture damage second bedroom ceiling" to CaptureDamage("bedroom 2", "ceiling"),
              "capture damage laundry room baseboard" to CaptureDamage("laundry room", "baseboard"),
              "capture damage ceiling in the hallway" to CaptureDamage("hallway", "ceiling"),
              "capture water damage kitchen ceiling" to CaptureDamage("kitchen", "ceiling"),
              "captured damage kitchen north wall" to CaptureDamage("kitchen", "north wall"),
              "capture damage kitchen under sink cabinet" to CaptureDamage("kitchen", "under sink cabinet"),
          ),
      )

  @Test
  fun damageWithPartsMissingOrUnknownWords() =
      check(
          listOf(
              "capture damage" to CaptureDamage(null, null),
              "capture damage kitchen" to CaptureDamage("kitchen", null),
              "capture damage north wall" to CaptureDamage(null, "north wall"),
              "capture damage ceiling" to CaptureDamage(null, "ceiling"),
              "capture damage sunroom skylight" to CaptureDamage("sunroom", "skylight"),
              "capture damage sunroom" to CaptureDamage("sunroom", null),
              "capture damage sunroom left side" to CaptureDamage("sunroom left", "side"),
          ),
      )

  @Test
  fun notes() =
      check(
          listOf(
              "note: subfloor soft by the cabinet" to Note("subfloor soft by the cabinet"),
              "note subfloor soft by the cabinet" to Note("subfloor soft by the cabinet"),
              "Note, subfloor soft by the cabinet." to Note("subfloor soft by the cabinet"),
              "add note musty smell in the hallway" to Note("musty smell in the hallway"),
              "add a note musty smell" to Note("musty smell"),
              "make a note drywall is bubbling" to Note("drywall is bubbling"),
              "new note homeowner says leak started Tuesday" to Note("homeowner says leak started tuesday"),
              "note that the shutoff valve is corroded" to Note("the shutoff valve is corroded"),
              "notes water heater is 12 years old" to Note("water heater is 12 years old"),
              "uh note moisture reading 30 percent" to Note("moisture reading 30 percent"),
              "note" to Note(""),
          ),
      )

  @Test
  fun sessionControl() =
      check(
          listOf(
              "pause" to Pause,
              "Pause." to Pause,
              "pause capture" to Pause,
              "resume" to Resume,
              "continue" to Resume,
              "resume capture" to Resume,
              "end walkthrough" to EndWalkthrough,
              "end walk-through" to EndWalkthrough,
              "end the walk through" to EndWalkthrough,
              "finish job" to EndWalkthrough,
              "stop inspection" to EndWalkthrough,
              "start walkthrough" to StartWalkthrough,
              "begin inspection" to StartWalkthrough,
              "new job" to StartWalkthrough,
              "retake" to Retake,
              "redo" to Retake,
              "take again" to Retake,
          ),
      )

  @Test
  fun conversationAndNoiseAreIgnored() =
      check(
          listOf(
              "" to null,
              "   " to null,
              "um" to null,
              "I'll capture the nameplate later" to null,
              "can you hold the ladder" to null,
              "stop" to null, // too easy to say by accident
              "end" to null,
              "the damage is pretty bad here" to null,
              "say resume to continue" to null, // our own TTS, if the mic hears it
              "pause the music and tell me about the weather today please" to null,
              "continue with the next room after lunch tomorrow" to null,
          ),
      )

  @Test
  fun captureWithoutTargetAsksForMore() =
      check(listOf("capture" to IncompleteCapture, "capture this" to IncompleteCapture, "capture the thing over there" to IncompleteCapture))

  @Test
  fun bestAlternativeWins() {
    // Recognizers return n-best lists; a later alternative may be the only one that parses.
    val result = CommandParser.parseBest(listOf("capture the main plate", "capture the name plate", "captured the nameplate"))
    assertEquals(CaptureNameplate to 1, result)
    assertEquals(null, CommandParser.parseBest(listOf("hello there", "hello their")))
  }

  @Test
  fun findsRoomInsideNotes() {
    assertEquals("kitchen", LocationParser.findRoom(CommandParser.normalize("sink in the kitchen is leaking")))
    assertEquals("master bathroom", LocationParser.findRoom(CommandParser.normalize("master bathroom vanity swollen")))
    assertEquals(null, LocationParser.findRoom(CommandParser.normalize("subfloor soft by the cabinet")))
  }
}
