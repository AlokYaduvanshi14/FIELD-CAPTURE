package com.fieldcapture.core.voice

/**
 * Turns a transcript into a [VoiceCommand]. It doesn't depend on any speech engine: Android's
 * recognizer, Meta's on-glasses ASR or typed test input all produce plain strings.
 *
 * Rules, chosen for a noisy site and a speaker who isn't addressing the phone:
 * - A command must start the utterance (after filler words). "I'll capture the nameplate later"
 *   is conversation, not a command.
 * - Common recognizer mishearings and trade synonyms are accepted ("name plate", "data plate",
 *   "captured", "capsure").
 * - Ending the walk-through needs an explicit object ("end walk-through"). A bare "stop" is too
 *   easy to say by accident.
 */
object CommandParser {

  fun parse(transcript: String): VoiceCommand? {
    val tokens = normalize(transcript)
    if (tokens.isEmpty()) return null
    val words = dropLeadingFillers(tokens)
    if (words.isEmpty()) return null

    return parseNote(words)
        ?: parseCapture(words)
        ?: parseSessionCommand(words)
  }

  /** Tries each recognizer alternative in order; the first that parses wins. */
  fun parseBest(alternatives: List<String>): Pair<VoiceCommand, Int>? {
    val parsed = alternatives.mapIndexedNotNull { index, text -> parse(text)?.let { it to index } }
    // "capture the main plate" (incomplete) must not beat "capture the name plate" further down.
    return parsed.firstOrNull { it.first != VoiceCommand.IncompleteCapture } ?: parsed.firstOrNull()
  }

  // --- note ------------------------------------------------------------------------------------

  private val NOTE_PREFIXES =
      listOf(
          listOf("add", "a", "note"),
          listOf("add", "note"),
          listOf("make", "a", "note"),
          listOf("new", "note"),
          listOf("take", "a", "note"),
          listOf("note", "that"),
          listOf("notes"),
          listOf("note"),
          listOf("knot"), // common mishearing of a clipped "note"
      )

  private fun parseNote(words: List<String>): VoiceCommand? {
    val prefix = NOTE_PREFIXES.firstOrNull { words.startsWith(it) } ?: return null
    // "notes" also starts real sentences ("notes are in the truck") only rarely on a site; a
    // note with no body is reported as such so the app can ask for it.
    val body = words.drop(prefix.size)
    return VoiceCommand.Note(body.joinToString(" "))
  }

  // --- capture ---------------------------------------------------------------------------------

  private val CAPTURE_VERBS = setOf("capture", "captured", "captures", "capturing", "capsure", "kapture", "capture's")
  private val ARTICLES = setOf("a", "an", "the", "this", "that", "some")

  private val NAMEPLATE_TARGETS =
      listOf(
          listOf("name", "plate"),
          listOf("nameplate"),
          listOf("nameplates"),
          listOf("name", "plates"),
          listOf("data", "plate"),
          listOf("rating", "plate"),
          listOf("serial", "plate"),
          listOf("label"),
          listOf("name", "tag"),
      )

  private val DAMAGE_TARGETS = listOf(listOf("damage"), listOf("damaged"), listOf("damages"), listOf("water", "damage"))

  private fun parseCapture(words: List<String>): VoiceCommand? {
    if (words.first() !in CAPTURE_VERBS) return null
    var rest = words.drop(1)
    rest = rest.dropWhile { it in ARTICLES }
    if (rest.isEmpty()) return VoiceCommand.IncompleteCapture

    NAMEPLATE_TARGETS.firstOrNull { rest.startsWith(it) }?.let { return VoiceCommand.CaptureNameplate }
    DAMAGE_TARGETS.firstOrNull { rest.startsWith(it) }?.let { target ->
      return LocationParser.parseDamage(rest.drop(target.size))
    }
    return VoiceCommand.IncompleteCapture
  }

  // --- session ---------------------------------------------------------------------------------

  private val WALKTHROUGH_OBJECTS =
      listOf(listOf("walk", "through"), listOf("walkthrough"), listOf("walk"), listOf("job"), listOf("inspection"), listOf("session"))

  private fun parseSessionCommand(words: List<String>): VoiceCommand? {
    val verb = words.first()
    val rest = words.drop(1).dropWhile { it in ARTICLES }
    val hasObject = WALKTHROUGH_OBJECTS.any { rest.startsWith(it) }
    return when {
      verb in setOf("pause", "paws", "pours") && rest.size <= 2 -> VoiceCommand.Pause
      (verb == "resume" || verb == "continue" || verb == "unpause") && rest.size <= 2 -> VoiceCommand.Resume
      verb in setOf("end", "stop", "finish", "complete") && hasObject -> VoiceCommand.EndWalkthrough
      verb in setOf("start", "begin", "new") && hasObject -> VoiceCommand.StartWalkthrough
      verb in setOf("retake", "redo") || (verb == "take" && rest.firstOrNull() == "again") -> VoiceCommand.Retake
      else -> null
    }
  }

  // --- text normalisation ----------------------------------------------------------------------

  private val FILLERS = setOf("um", "umm", "uh", "uhh", "er", "erm", "ok", "okay", "so", "and", "hey", "alright", "right", "please", "now")

  internal fun normalize(text: String): List<String> =
      text.lowercase()
          .replace('-', ' ')
          .replace(Regex("[^a-z0-9' ]"), " ")
          .split(' ')
          .map { it.trim('\'') }
          .filter { it.isNotBlank() }

  private fun dropLeadingFillers(tokens: List<String>): List<String> = tokens.dropWhile { it in FILLERS }
}

internal fun List<String>.startsWith(prefix: List<String>): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

sealed interface VoiceCommand {
  data object CaptureNameplate : VoiceCommand

  /** [room] and [surface] are null when not spoken; the app may infer them from context. */
  data class CaptureDamage(val room: String?, val surface: String?) : VoiceCommand

  /** [text] is the spoken note, possibly empty if the speaker stopped after "note". */
  data class Note(val text: String) : VoiceCommand

  /** "capture" with no recognisable target: worth a short hint. */
  data object IncompleteCapture : VoiceCommand

  data object Pause : VoiceCommand

  data object Resume : VoiceCommand

  data object EndWalkthrough : VoiceCommand

  data object StartWalkthrough : VoiceCommand

  data object Retake : VoiceCommand
}
