package io.github.chasedreaminfinity.voiceagent.voice

import org.junit.Assert.*
import org.junit.Test

class TtsEngineTest {

    @Test
    fun `extractSentences returns empty when no sentence boundary`() {
        val buf = StringBuilder("Hello there")
        val result = TtsEngine.extractSentences(buf)
        assertTrue(result.isEmpty())
        assertEquals("Hello there", buf.toString())
    }

    @Test
    fun `extractSentences splits on period`() {
        val buf = StringBuilder("Hello world. How are you")
        val result = TtsEngine.extractSentences(buf)
        assertEquals(listOf("Hello world."), result)
        assertEquals("How are you", buf.toString())
    }

    @Test
    fun `extractSentences splits on question mark`() {
        val buf = StringBuilder("How are you? I am fine.")
        val result = TtsEngine.extractSentences(buf)
        assertEquals(listOf("How are you?", "I am fine."), result)
        assertTrue(buf.isEmpty())
    }

    @Test
    fun `extractSentences splits on exclamation`() {
        val buf = StringBuilder("Wow! That is great! More text")
        val result = TtsEngine.extractSentences(buf)
        assertEquals(listOf("Wow!", "That is great!"), result)
        assertEquals("More text", buf.toString())
    }

    @Test
    fun `extractSentences handles multiple sentences in one chunk`() {
        val buf = StringBuilder("First. Second. Third.")
        val result = TtsEngine.extractSentences(buf)
        assertEquals(listOf("First.", "Second.", "Third."), result)
        assertTrue(buf.isEmpty())
    }

    @Test
    fun `extractSentences does not split on decimal numbers`() {
        val buf = StringBuilder("The price is 3.14 dollars. Done")
        val result = TtsEngine.extractSentences(buf)
        // "3.14" — the dot is followed by a digit, not whitespace, so no split there
        assertEquals(listOf("The price is 3.14 dollars."), result)
        assertEquals("Done", buf.toString())
    }

    @Test
    fun `extractSentences splits on Chinese full-width period`() {
        val buf = StringBuilder("现在是下午五点。东京天气不错")
        val result = TtsEngine.extractSentences(buf)
        assertEquals(listOf("现在是下午五点。"), result)
        assertEquals("东京天气不错", buf.toString())
    }

    @Test
    fun `extractSentences splits on Chinese question and exclamation marks`() {
        val buf = StringBuilder("你好吗？我很好!再见")
        val result = TtsEngine.extractSentences(buf)
        // Mixed CJK and ASCII terminators — the ASCII '!' here is followed by
        // CJK directly (no whitespace), so it doesn't split on the ASCII rule;
        // the CJK '？' splits cleanly.
        assertEquals(listOf("你好吗？"), result)
        assertEquals("我很好!再见", buf.toString())
    }

    @Test
    fun `extractSentences splits on full-width Chinese exclamation mark`() {
        val buf = StringBuilder("太好了！谢谢")
        val result = TtsEngine.extractSentences(buf)
        assertEquals(listOf("太好了！"), result)
        assertEquals("谢谢", buf.toString())
    }
}
