package io.github.chasedreaminfinity.voiceagent.voice

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PhonemeTokenizerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val miniVocab: Map<String, Int> = mapOf(
        "$" to 0, ";" to 1, ":" to 2, "," to 3, "." to 4,
        "h" to 50, "e" to 51, "l" to 52, "o" to 53, " " to 54,
        // Couple of unicode IPA chars to verify multi-codepoint handling.
        "ɑ" to 60, "ʃ" to 61, "ə" to 62,
    )

    @Test
    fun `tokenize maps each char via vocab`() {
        val tok = PhonemeTokenizer(miniVocab)
        assertArrayEquals(
            intArrayOf(50, 51, 52, 52, 53),
            tok.tokenize("hello"),
        )
    }

    @Test
    fun `tokenize skips unknown chars`() {
        val tok = PhonemeTokenizer(miniVocab)
        // 'x' isn't in vocab — silently dropped, matching kokoro-onnx behavior.
        assertArrayEquals(
            intArrayOf(50, 51, 52, 52, 53),
            tok.tokenize("hexllo"),
        )
    }

    @Test
    fun `tokenize handles unicode IPA chars`() {
        val tok = PhonemeTokenizer(miniVocab)
        assertArrayEquals(intArrayOf(60, 61, 62), tok.tokenize("ɑʃə"))
    }

    @Test
    fun `tokenize empty returns empty`() {
        val tok = PhonemeTokenizer(miniVocab)
        assertArrayEquals(IntArray(0), tok.tokenize(""))
    }

    @Test
    fun `withBoundaries pads both ends`() {
        val tok = PhonemeTokenizer(miniVocab)
        val ids = intArrayOf(50, 51)
        assertArrayEquals(intArrayOf(0, 50, 51, 0), tok.withBoundaries(ids))
    }

    @Test
    fun `withBoundaries on empty still emits a pair of pads`() {
        val tok = PhonemeTokenizer(miniVocab)
        assertArrayEquals(intArrayOf(0, 0), tok.withBoundaries(IntArray(0)))
    }

    @Test
    fun `encode tokenizes and pads`() {
        val tok = PhonemeTokenizer(miniVocab)
        assertArrayEquals(intArrayOf(0, 50, 51, 52, 52, 53, 0), tok.encode("hello"))
    }

    @Test
    fun `encode uses configured PAD id when not zero`() {
        val tok = PhonemeTokenizer(miniVocab + ("$" to 99))
        assertArrayEquals(intArrayOf(99, 50, 51, 99), tok.encode("he"))
    }

    @Test
    fun `fromJsonFile parses object map`() {
        val file = tmp.newFile("vocab.json")
        file.writeText("""{"$": 0, "h": 50, "e": 51, "l": 52, "o": 53}""")
        val tok = PhonemeTokenizer.fromJsonFile(file)
        assertNotNull(tok)
        assertArrayEquals(intArrayOf(50, 51, 52, 52, 53), tok!!.tokenize("hello"))
    }

    @Test
    fun `fromJsonFile returns null on missing file`() {
        val file = File(tmp.root, "missing.json")
        assertNull(PhonemeTokenizer.fromJsonFile(file))
    }

    @Test
    fun `fromJsonFile returns null on malformed json`() {
        val file = tmp.newFile("vocab.json")
        file.writeText("not a json object at all {{{")
        assertNull(PhonemeTokenizer.fromJsonFile(file))
    }

    @Test
    fun `fromJsonFile returns null on empty object`() {
        val file = tmp.newFile("vocab.json")
        file.writeText("{}")
        assertNull(PhonemeTokenizer.fromJsonFile(file))
    }

    @Test
    fun `fromJsonFile returns null when array not object`() {
        val file = tmp.newFile("vocab.json")
        file.writeText("""[1, 2, 3]""")
        assertNull(PhonemeTokenizer.fromJsonFile(file))
    }
}
