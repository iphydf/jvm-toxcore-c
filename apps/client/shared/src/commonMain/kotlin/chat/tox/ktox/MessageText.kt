package chat.tox.ktox

import java.util.Locale

/** Detected message link with text span offsets and target URL. */
data class TextLink(
    val start: Int,
    val end: Int,
    val url: String,
)

// A link can start a word or follow opening brackets, quotes or emphasis marks (GitHub autolink rules).
private val CANDIDATES =
    Regex(
        """(?<=^|[\s(\[{<"'*_~])(?:(?:https?://|www\.)[^\s<>"]+|[\w.+-]+@[\w-]+(?:\.[\w-]+)+)""",
        RegexOption.IGNORE_CASE,
    )

private val WEB = Regex("^(?:https?://|www\\.)", RegexOption.IGNORE_CASE)
private val SCHEME = Regex("^https?://", RegexOption.IGNORE_CASE)

// No underscores in the last two parts of the domain.
private val DOMAIN = Regex("^(?:https?://)?(?:[\\w-]+\\.)*[a-z0-9-]+\\.[a-z0-9-]+(?:[/?#:]|$)", RegexOption.IGNORE_CASE)

// Characters dropped from the end of a link. Closing brackets that don't close anything in the link are dropped too.
private const val TRAILING = "?!.,:;*_~'"
private val OPENERS = mapOf(')' to '(', ']' to '[', '}' to '{')

private fun trimmed(candidate: String): String {
    var link = candidate
    while (link.isNotEmpty()) {
        val last = link.last()
        val opener = OPENERS[last]
        if (last !in TRAILING && (opener == null || link.count { it == last } <= link.count { it == opener })) break
        link = link.dropLast(1)
    }
    return link
}

private fun link(
    start: Int,
    candidate: String,
): TextLink? {
    if (!WEB.containsMatchIn(candidate)) {
        if (candidate.endsWith('-') || candidate.endsWith('_')) return null
        return TextLink(start, start + candidate.length, "mailto:$candidate")
    }
    val link = trimmed(candidate)
    if (!DOMAIN.containsMatchIn(link)) return null
    return TextLink(start, start + link.length, if (SCHEME.containsMatchIn(link)) link else "https://$link")
}

/** Find the web links and email addresses in [text], in order. */
fun findLinks(text: String): List<TextLink> = CANDIDATES.findAll(text).mapNotNull { link(it.range.first, it.value) }.toList()

/** A run of quoted or unquoted lines in a message. */
data class TextPart(
    val text: String,
    val quote: Boolean,
)

/**
 * Split [text] into quoted and unquoted parts. Quoted lines start with `> `, or are just `>` for an empty line. Faces
 * like `>_<` stay text. A message of only empty quotes stays text too, because otherwise it would show nothing.
 */
fun textParts(text: String): List<TextPart> {
    val parts = mutableListOf<TextPart>()
    for (line in text.split('\n')) {
        val quote = line.startsWith("> ") || line == ">"
        val shown = if (quote) line.removePrefix(">").removePrefix(" ") else line
        val last = parts.lastOrNull()
        if (last?.quote == quote) {
            parts[parts.lastIndex] = last.copy(text = last.text + "\n" + shown)
        } else {
            parts += TextPart(shown, quote)
        }
    }
    return if (parts.all { it.quote && it.text.isBlank() }) listOf(TextPart(text, quote = false)) else parts
}

/** Get [text] without quoted lines, for lists and notifications. A message that is only a quote stays whole. */
fun unquoted(text: String): String = textParts(text).filterNot { it.quote }.joinToString("\n") { it.text }.ifEmpty { text }

/**
 * Parse the name and text of a message that a bot relayed from another network as `<name> text`. Return `null` if
 * [text] isn't in that form. Names may contain `> `, so we pick the longest of [names] that the text starts with.
 * Otherwise, the name ends at the first `> `.
 */
fun relayed(
    names: List<String>,
    text: String,
): Relayed? {
    val rest = text.removePrefix("<").takeIf { it.length < text.length } ?: return null
    val known = names.filter { it.isNotEmpty() && rest.startsWith("$it> ") }.maxOfOrNull { it.length }
    val end = known ?: rest.indexOf("> ").takeIf { it >= 0 } ?: return null
    val name = rest.substring(0, end)
    val said = rest.substring(end + 2)
    return if (name.isEmpty() || said.isEmpty()) null else Relayed(name, said)
}

/**
 * Get [text] as chats show it. Text stops at a zero byte, so we show each zero byte as `\0`. If [hideAfterZero] is
 * true, we only show the size of the text after the first zero byte, e.g. `hi\0[12 bytes]`.
 */
fun shownText(
    text: String,
    hideAfterZero: Boolean,
): String {
    val zero = text.indexOf('\u0000')
    if (zero < 0) return text
    if (!hideAfterZero) return text.replace("\u0000", "\\0")
    return "${text.substring(0, zero)}\\0[${text.substring(zero + 1).encodeToByteArray().size} bytes]"
}

/** A place on Earth. A message holds one as `geo:latitude,longitude`. */
data class Location(
    val latitude: Double,
    val longitude: Double,
) {
    /**
     * `geo:` URI rounded to 6 decimal places (about 10 cm). This already exceeds phone GPS precision.
     */
    val text: String get() = String.format(Locale.ROOT, "geo:%.6f,%.6f", latitude, longitude)
}

private val GEO = Regex("""^geo:(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)$""")

/** Parse [text] as a location. Return `null` unless the whole message is a location. */
fun location(text: String): Location? {
    val match = GEO.matchEntire(text) ?: return null
    val latitude = match.groupValues[1].toDouble()
    val longitude = match.groupValues[2].toDouble()
    return Location(latitude, longitude).takeIf { latitude in -90.0..90.0 && longitude in -180.0..180.0 }
}

/** Maximum emoji count for rendering an emoji-only message at large size. */
private const val MAX_EMOJI = 3

/** Return true if [text] is 1 to [MAX_EMOJI] emoji and nothing else. */
fun emojiOnly(text: String): Boolean {
    val points = text.codePoints().toArray()
    var at = 0
    var count = 0
    while (at < points.size) {
        if (count == MAX_EMOJI) return false
        at = emojiEnd(points, at) ?: return false
        count++
    }
    return count > 0
}

/** Get the end of the emoji at [start]. Return `null` if there's no emoji there. */
private fun emojiEnd(
    points: IntArray,
    start: Int,
): Int? {
    val c = points[start]
    val next = points.getOrNull(start + 1)
    return when {
        // A flag: 2 regional indicators.
        regional(c) -> {
            if (next != null && regional(next)) start + 2 else null
        }

        c in KEYCAPS -> {
            var at = start + 1
            while (points.getOrNull(at) == VS16) at++
            if (points.getOrNull(at) == KEYCAP) at + 1 else null
        }

        pictographic(c) -> {
            joined(points, start)
        }

        else -> {
            null
        }
    }
}

/** Get the end of the pictograph at [start], with modifiers and anything joined to it. */
private fun joined(
    points: IntArray,
    start: Int,
): Int? {
    var at = modified(points, start) ?: return null
    while (points.getOrNull(at) == ZWJ && points.getOrNull(at + 1)?.let(::pictographic) == true) {
        at = modified(points, at + 1) ?: return null
    }
    return at
}

/** Get the end of the pictograph at [start], with any skin tone, presentation selector or flag tags. */
private fun modified(
    points: IntArray,
    start: Int,
): Int? {
    val c = points[start]
    val next = points.getOrNull(start + 1)
    // Text-style pictographs are only emoji with the selector or a skin tone.
    if (next != VS16 && !presentsAsEmoji(c) && (next == null || !tone(next))) return null
    var at = start + 1
    while (points.getOrNull(at)?.let { tone(it) || it == VS16 || it in TAGS } == true) at++
    return at
}

private const val VS16 = 0xfe0f
private const val ZWJ = 0x200d
private const val KEYCAP = 0x20e3
private val KEYCAPS = "0123456789#*".map { it.code }.toSet()
private val TAGS = 0xe0020..0xe007f

private fun regional(c: Int) = c in 0x1f1e6..0x1f1ff

private fun tone(c: Int) = c in 0x1f3fb..0x1f3ff

/**
 * Match Unicode `Extended_Pictographic` code points within common emoji keyboard ranges.
 */
private fun pictographic(c: Int) = (c in 0x1f000..0x1faff && !regional(c) && !tone(c)) || PICTOGRAPHIC.any { c in it }

private val PICTOGRAPHIC =
    listOf(
        0xa9..0xa9,
        0xae..0xae,
        0x203c..0x203c,
        0x2049..0x2049,
        0x2122..0x2122,
        0x2139..0x2139,
        0x2194..0x2199,
        0x21a9..0x21aa,
        0x231a..0x231b,
        0x2328..0x2328,
        0x23cf..0x23cf,
        0x23e9..0x23f3,
        0x23f8..0x23fa,
        0x24c2..0x24c2,
        0x25aa..0x25ab,
        0x25b6..0x25b6,
        0x25c0..0x25c0,
        0x25fb..0x25fe,
        0x2600..0x27bf,
        0x2934..0x2935,
        0x2b05..0x2b07,
        0x2b1b..0x2b1c,
        0x2b50..0x2b50,
        0x2b55..0x2b55,
        0x3030..0x3030,
        0x303d..0x303d,
        0x3297..0x3297,
        0x3299..0x3299,
    )

/** Pictographs that show as emoji without the presentation selector. */
private fun presentsAsEmoji(c: Int) = if (c >= 0x1f000) c !in TEXT_STYLE_SINCE_1F000 else EMOJI_STYLE.any { c in it }

private val TEXT_STYLE_SINCE_1F000 = setOf(0x1f170, 0x1f171, 0x1f17e, 0x1f17f, 0x1f202, 0x1f237, 0x1f321)

private val EMOJI_STYLE =
    listOf(
        0x231a..0x231b,
        0x23e9..0x23ec,
        0x23f0..0x23f0,
        0x23f3..0x23f3,
        0x25fd..0x25fe,
        0x2614..0x2615,
        0x2648..0x2653,
        0x267f..0x267f,
        0x2693..0x2693,
        0x26a1..0x26a1,
        0x26aa..0x26ab,
        0x26bd..0x26be,
        0x26c4..0x26c5,
        0x26ce..0x26ce,
        0x26d4..0x26d4,
        0x26ea..0x26ea,
        0x26f2..0x26f3,
        0x26f5..0x26f5,
        0x26fa..0x26fa,
        0x26fd..0x26fd,
        0x2705..0x2705,
        0x270a..0x270b,
        0x2728..0x2728,
        0x274c..0x274c,
        0x274e..0x274e,
        0x2753..0x2755,
        0x2757..0x2757,
        0x2795..0x2797,
        0x27b0..0x27b0,
        0x27bf..0x27bf,
        0x2b1b..0x2b1c,
        0x2b50..0x2b50,
        0x2b55..0x2b55,
    )
