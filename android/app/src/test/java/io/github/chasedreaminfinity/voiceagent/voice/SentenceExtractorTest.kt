package io.github.chasedreaminfinity.voiceagent.voice

import org.junit.Assert.*
import org.junit.Test

class SentenceExtractorTest {

    @Test
    fun `extractSentences returns empty when no sentence boundary`() {
        val buf = StringBuilder("Hello there")
        val result = SentenceExtractor.extractSentences(buf)
        assertTrue(result.isEmpty())
        assertEquals("Hello there", buf.toString())
    }

    @Test
    fun `extractSentences splits on period`() {
        val buf = StringBuilder("Hello world. How are you")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("Hello world."), result)
        assertEquals("How are you", buf.toString())
    }

    @Test
    fun `extractSentences splits on question mark`() {
        val buf = StringBuilder("How are you? I am fine.")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("How are you?", "I am fine."), result)
        assertTrue(buf.isEmpty())
    }

    @Test
    fun `extractSentences splits on exclamation`() {
        val buf = StringBuilder("Wow! That is great! More text")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("Wow!", "That is great!"), result)
        assertEquals("More text", buf.toString())
    }

    @Test
    fun `extractSentences handles multiple sentences in one chunk`() {
        val buf = StringBuilder("First. Second. Third.")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("First.", "Second.", "Third."), result)
        assertTrue(buf.isEmpty())
    }

    @Test
    fun `extractSentences does not split on decimal numbers`() {
        val buf = StringBuilder("The price is 3.14 dollars. Done")
        val result = SentenceExtractor.extractSentences(buf)
        // "3.14" — the dot is followed by a digit, not whitespace, so no split there
        assertEquals(listOf("The price is 3.14 dollars."), result)
        assertEquals("Done", buf.toString())
    }

    @Test
    fun `extractSentences splits on Chinese full-width period`() {
        val buf = StringBuilder("现在是下午五点。东京天气不错")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("现在是下午五点。"), result)
        assertEquals("东京天气不错", buf.toString())
    }

    @Test
    fun `extractSentences splits on Chinese question and exclamation marks`() {
        val buf = StringBuilder("你好吗？我很好!再见")
        val result = SentenceExtractor.extractSentences(buf)
        // Mixed CJK and ASCII terminators — the ASCII '!' here is followed by
        // CJK directly (no whitespace), so it doesn't split on the ASCII rule;
        // the CJK '？' splits cleanly.
        assertEquals(listOf("你好吗？"), result)
        assertEquals("我很好!再见", buf.toString())
    }

    @Test
    fun `extractSentences splits on full-width Chinese exclamation mark`() {
        val buf = StringBuilder("太好了！谢谢")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("太好了！"), result)
        assertEquals("谢谢", buf.toString())
    }

    // ---------------------- clause-level chunking ----------------------

    @Test
    fun `comma after enough words flushes clause`() {
        val buf = StringBuilder("I think we should consider doing this carefully, perhaps later.")
        val result = SentenceExtractor.extractSentences(buf)
        // First chunk = the comma-terminated clause (8 words). Second
        // chunk = the rest of the sentence terminated by '.'.
        assertEquals(
            listOf(
                "I think we should consider doing this carefully,",
                "perhaps later.",
            ),
            result,
        )
        assertTrue(buf.isEmpty())
    }

    @Test
    fun `comma below threshold does not flush`() {
        val buf = StringBuilder("Yes, sure, OK.")
        val result = SentenceExtractor.extractSentences(buf)
        // Each comma is well below 6 words; only the trailing '.' flushes.
        assertEquals(listOf("Yes, sure, OK."), result)
        assertTrue(buf.isEmpty())
    }

    @Test
    fun `comma inside number does not flush mid-number`() {
        val buf = StringBuilder("The cost is 1,234 dollars and counting today.")
        val result = SentenceExtractor.extractSentences(buf)
        // The "1,234" comma is followed by a digit (not whitespace), so
        // the trailing-whitespace gate suppresses it. Only '.' flushes.
        assertEquals(listOf("The cost is 1,234 dollars and counting today."), result)
        assertTrue(buf.isEmpty())
    }

    @Test
    fun `colon in time does not flush`() {
        val buf = StringBuilder("It is 3:30 PM and counting now please")
        val result = SentenceExtractor.extractSentences(buf)
        // No flushable boundary: ':' in "3:30" is followed by '3' (digit).
        // Buffer stays as-is for the next call.
        assertTrue(result.isEmpty())
        assertEquals("It is 3:30 PM and counting now please", buf.toString())
    }

    @Test
    fun `semicolon flushes past threshold`() {
        val buf = StringBuilder("We did this thing carefully and slowly; then we paused.")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(
            listOf(
                "We did this thing carefully and slowly;",
                "then we paused.",
            ),
            result,
        )
    }

    @Test
    fun `em-dash flushes regardless of word count`() {
        // "We considered carefully" = 3 words, below MIN_CLAUSE_WORDS = 6.
        // Em-dash flushes anyway because the boundary is unambiguously
        // strong and the dash never appears inside word tokens.
        val buf = StringBuilder("We considered carefully — and then decided to wait.")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(
            listOf(
                "We considered carefully —",
                "and then decided to wait.",
            ),
            result,
        )
    }

    @Test
    fun `CJK clause marks flush regardless of length`() {
        // CJK clause marks are semantically reliable and short fragments
        // are acceptable — Kokoro doesn't speak CJK anyway, the routing
        // layer sends these to system TTS.
        val buf = StringBuilder("你好，世界。")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("你好，", "世界。"), result)
        assertTrue(buf.isEmpty())
    }

    @Test
    fun `default minClauseWords keeps backward compatibility`() {
        // Calling without the threshold arg behaves exactly as today's
        // sentence-only mode for inputs with no flushable clause
        // boundaries past MIN_CLAUSE_WORDS.
        val buf = StringBuilder("Hello world. How are you")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("Hello world."), result)
        assertEquals("How are you", buf.toString())
    }

    @Test
    fun `comma at exactly threshold flushes`() {
        // Boundary case: 6 words, exactly at the threshold. Should flush.
        val buf = StringBuilder("a b c d e f, then continue")
        val result = SentenceExtractor.extractSentences(buf)
        assertEquals(listOf("a b c d e f,"), result)
        assertEquals("then continue", buf.toString())
    }

    @Test
    fun `custom minClauseWords parameter is respected`() {
        // Lower threshold to 3 — even the short "Yes, sure" clause flushes.
        val buf = StringBuilder("Yes, sure, OK.")
        val result = SentenceExtractor.extractSentences(buf, minClauseWords = 1)
        assertEquals(listOf("Yes,", "sure,", "OK."), result)
        assertTrue(buf.isEmpty())
    }
}
