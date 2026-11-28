package com.fieldcapture.core.voice

/**
 * Pulls a room and a surface out of the words after "capture damage". Speakers vary the order
 * and padding ("kitchen north wall", "in the kitchen on the north wall", "north wall, kitchen"),
 * so this matches known vocabulary anywhere in the phrase instead of relying on position. Words it
 * doesn't know are kept rather than dropped ("sunroom" is still a room); the extraction step on
 * the back office can normalise them later.
 */
object LocationParser {

  private val PADDING = setOf("in", "on", "at", "the", "of", "a", "an", "to", "inside", "for")

  /** Multi-word entries first so "master bedroom" wins over "bedroom". */
  private val ROOMS: List<List<String>> =
      listOf(
              "master bedroom", "primary bedroom", "guest bedroom", "master bathroom", "primary bathroom",
              "guest bathroom", "half bath", "powder room", "living room", "dining room", "family room",
              "laundry room", "utility room", "mud room", "crawl space", "front entry", "great room",
              "kitchen", "bathroom", "bath", "bedroom", "basement", "attic", "garage", "closet", "office",
              "den", "hallway", "hall", "stairwell", "stairs", "porch", "deck", "foyer", "pantry",
              "nursery", "mudroom", "crawlspace", "entryway", "laundry", "exterior", "roof", "loft",
          )
          .map { it.split(' ') }
          .sortedByDescending { it.size }

  private val DIRECTIONS =
      setOf("north", "south", "east", "west", "northeast", "northwest", "southeast", "southwest", "left", "right", "back", "front", "rear", "exterior", "interior")

  private val SURFACES: List<List<String>> =
      listOf(
              "window sill", "door frame", "water heater", "wall", "walls", "ceiling", "floor", "flooring",
              "subfloor", "baseboard", "baseboards", "cabinet", "cabinets", "vanity", "countertop", "counter",
              "window", "door", "trim", "drywall", "insulation", "carpet", "tile", "pipe", "pipes", "joist",
              "beam", "stairs", "skylight", "duct", "vent",
          )
          .map { it.split(' ') }
          .sortedByDescending { it.size }

  private val NUMBER_WORDS =
      mapOf("one" to "1", "two" to "2", "to" to "2", "too" to "2", "three" to "3", "four" to "4", "for" to "4", "five" to "5")
  private val ORDINALS = mapOf("first" to "1", "second" to "2", "third" to "3", "fourth" to "4", "fifth" to "5")
  private val NUMBERED_ROOMS = setOf("bedroom", "bathroom", "bath", "closet")

  fun parseDamage(words: List<String>): VoiceCommand.CaptureDamage {
    val tokens = words.toMutableList()
    var room = takeRoom(tokens)
    val surfaceSpan = findSurface(tokens)

    if (surfaceSpan == null) {
      val leftover = tokens.filter { it !in PADDING }
      return when {
        leftover.isEmpty() -> VoiceCommand.CaptureDamage(room, null)
        room != null -> VoiceCommand.CaptureDamage(room, leftover.joinToString(" "))
        // Unknown vocabulary: "capture damage sunroom left side". Last word is the surface.
        leftover.size == 1 -> VoiceCommand.CaptureDamage(leftover[0], null)
        else -> VoiceCommand.CaptureDamage(leftover.dropLast(1).joinToString(" "), leftover.last())
      }
    }

    val (from, to, normalized) = surfaceSpan
    val before = tokens.subList(0, from).filter { it !in PADDING }
    val after = tokens.subList(to, tokens.size).filter { it !in PADDING }
    // Words around a known surface qualify it ("under sink cabinet"), unless no room was found,
    // in which case the words before it are most likely the room ("sunroom skylight").
    if (room == null && before.isNotEmpty()) {
      room = before.joinToString(" ")
      return VoiceCommand.CaptureDamage(room, (listOf(normalized) + after).joinToString(" "))
    }
    return VoiceCommand.CaptureDamage(room, (before + normalized + after).joinToString(" "))
  }

  /** Finds the first known room in [words], e.g. for notes ("note kitchen sink leaking"). */
  fun findRoom(words: List<String>): String? = takeRoom(words.toMutableList())

  private fun takeRoom(tokens: MutableList<String>): String? {
    // "second bedroom" -> "bedroom 2"
    for (i in 0 until tokens.size - 1) {
      val ordinal = ORDINALS[tokens[i]] ?: continue
      if (tokens[i + 1] in NUMBERED_ROOMS) {
        val name = "${tokens[i + 1]} $ordinal"
        tokens.subList(i, i + 2).clear()
        return name
      }
    }
    val (start, match) = findFirst(tokens, ROOMS) ?: return null
    var end = start + match.size
    var name = match.joinToString(" ")
    // "bedroom 2", "bedroom two", recognizer's "bedroom to"
    if (match.last() in NUMBERED_ROOMS && end < tokens.size) {
      val next = tokens[end]
      val number = next.takeIf { it.all(Char::isDigit) } ?: NUMBER_WORDS[next]
      if (number != null) {
        name = "$name $number"
        end++
      }
    }
    tokens.subList(start, end).clear()
    return name
  }

  /** Span [from, to) of the first known surface (with its direction) and its normal form. */
  private fun findSurface(tokens: List<String>): Triple<Int, Int, String>? {
    val (start, match) = findFirst(tokens, SURFACES) ?: return null
    var from = start
    var to = start + match.size
    var direction: String? = null
    // Direction before ("north wall") or after ("wall north"); normalised to "north wall".
    if (from > 0 && tokens[from - 1] in DIRECTIONS) {
      direction = tokens[from - 1]
      from--
    } else if (to < tokens.size && tokens[to] in DIRECTIONS) {
      direction = tokens[to]
      to++
    }
    val normalized = listOfNotNull(direction).plus(match).joinToString(" ")
    return Triple(from, to, normalized)
  }

  private fun findFirst(tokens: List<String>, vocabulary: List<List<String>>): Pair<Int, List<String>>? {
    for (i in tokens.indices) {
      val tail = tokens.subList(i, tokens.size)
      vocabulary.firstOrNull { tail.startsWith(it) }?.let { return i to it }
    }
    return null
  }
}
