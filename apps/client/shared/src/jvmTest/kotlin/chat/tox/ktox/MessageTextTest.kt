package chat.tox.ktox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessageTextTest {
    private fun links(text: String) = findLinks(text).map { text.substring(it.start, it.end) to it.url }

    @Test
    fun links_webAndEmail() {
        assertEquals(
            listOf("https://tox.chat/download" to "https://tox.chat/download", "www.example.org" to "https://www.example.org"),
            links("get it at https://tox.chat/download or www.example.org."),
        )
        assertEquals(listOf("me@example.org" to "mailto:me@example.org"), links("mail me@example.org"))
    }

    @Test
    fun links_leaveOutWhatEndsTheSentence() {
        assertEquals(listOf("https://example.org/a_(b)" to "https://example.org/a_(b)"), links("(see https://example.org/a_(b)))"))
        assertEquals(listOf("https://example.org" to "https://example.org"), links("\"https://example.org\"?!"))
    }

    @Test
    fun links_onlyAtTheStartOfAWord() {
        assertEquals(emptyList(), links("xhttps://example.org me@localhost file.txt"))
    }

    @Test
    fun quotes_answerUnderTheQuotedLines() {
        val sent = Reply("Alice", "Coming?\nAt 8").message("Yes.")
        assertEquals("> Coming?\n> At 8\nYes.", sent)
        assertEquals(listOf(TextPart("Coming?\nAt 8", quote = true), TextPart("Yes.", quote = false)), textParts(sent))
        assertEquals("Yes.", unquoted(sent))
    }

    @Test
    fun quotes_emptyLinesAndFacesThatAreNoQuotes() {
        assertEquals(listOf(TextPart("a\n\nb", quote = true)), textParts("> a\n>\n> b"))
        assertEquals(listOf(TextPart(">_< oops", quote = false)), textParts(">_< oops"))
        assertEquals(listOf(TextPart(">", quote = false)), textParts(">"))
        assertEquals(listOf(TextPart("> \n>", quote = false)), textParts("> \n>"))
    }

    @Test
    fun relayed_byTheLongestKnownName() {
        assertEquals(Relayed("Bob", "a> b"), relayed(emptyList(), "<Bob> a> b"))
        assertEquals(Relayed("Bob> a", "b"), relayed(listOf("Bo", "Bob> a"), "<Bob> a> b"))
        for (text in listOf("<> x", "<Bob>x", "Bob> x", "not relayed")) assertEquals(null, relayed(emptyList(), text))
    }

    @Test
    fun zeroBytes_showOrHideTheRest() {
        assertEquals("hi\\0there", shownText("hi\u0000there", hideAfterZero = false))
        assertEquals("hi\\0[6 bytes]", shownText("hi\u0000thére", hideAfterZero = true))
        assertEquals("plain", shownText("plain", hideAfterZero = true))
    }

    @Test
    fun locations_fromGeoText() {
        assertEquals(Location(52.37, -4.9), location("geo:52.37,-4.9"))
        assertEquals("geo:52.370000,-4.900000", Location(52.37, -4.9).text)
        assertEquals(Location(52.37, -4.9), location(Location(52.37, -4.9).text))
        for (text in listOf("geo:91,0", "geo:1,2 and more", "where? geo:1,2")) assertEquals(null, location(text))
    }

    @Test
    fun emojiOnly_upToThree() {
        assertTrue(emojiOnly("🙂"))
        assertTrue(emojiOnly("👍🏽🇳🇱❤️"))
        // Family emoji composed from multiple code points.
        assertTrue(emojiOnly("👨‍👩‍👧‍👦"))
        assertTrue(emojiOnly("1️⃣"))
        assertFalse(emojiOnly("🙂🙂🙂🙂"))
        assertFalse(emojiOnly("hi 🙂"))
        assertFalse(emojiOnly(""))
        // Text-style symbols without the emoji selector.
        assertFalse(emojiOnly("©"))
        assertFalse(emojiOnly("1"))
    }
}
