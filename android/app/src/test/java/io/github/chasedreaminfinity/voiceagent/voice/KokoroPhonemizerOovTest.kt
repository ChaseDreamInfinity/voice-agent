package io.github.chasedreaminfinity.voiceagent.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * OOV (out-of-vocabulary) handling for [KokoroPhonemizer]. The dict ships
 * ~275k common English words but no proper nouns, contractions, or
 * neologisms, so the wrapper layers four lookup paths: dict → fallback
 * table → grapheme-to-phoneme → letter-by-letter spell. These tests
 * verify the grapheme-to-phoneme layer pronounces names approximately
 * instead of spelling them out.
 */
class KokoroPhonemizerOovTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun dictWith(vararg pairs: Pair<String, String>): File {
        val file = tmp.newFile("phoneme_dict.json")
        // Wrap in en_us block so the load path matches production format.
        // Always include a sentinel entry — production parser treats an
        // empty dict as init failure, and these tests want the dict path
        // to succeed (with or without the caller's own entries).
        val all = listOf("__sentinel__" to "x") + pairs.toList()
        val sb = StringBuilder("""{"en_us":{""")
        all.forEachIndexed { i, (k, v) ->
            if (i > 0) sb.append(",")
            sb.append("\"$k\":\"$v\"")
        }
        sb.append("""}}""")
        file.writeText(sb.toString())
        return file
    }

    @Test
    fun `proper noun goes through grapheme-to-phoneme, not letter spell`() = runBlocking {
        val p = KokoroPhonemizer(dictWith("hello" to "həlˈoʊ"))
        val result = p.phonemize("Pringtok")
        assertNotNull(result)
        // Grapheme path emits a continuous phoneme stream with no
        // whitespace; letter-spell would space-separate the letter
        // names. Asserting on the no-space property keeps the test
        // robust to tweaks of individual phoneme defaults.
        assertFalse(
            "OOV proper noun should not be spelled letter by letter — got: $result",
            result!!.contains(" "),
        )
        // Specific phonemes we expect for "Pringtok": 'p', 'ng' digraph, 't'.
        assertTrue("expected 'p' start", result.startsWith("p"))
        assertTrue("expected ŋ digraph for 'ng'", result.contains("ŋ"))
        assertTrue("expected 't'", result.contains("t"))
    }

    @Test
    fun `dict entry preferred over grapheme rules`() = runBlocking {
        val p = KokoroPhonemizer(dictWith("hello" to "həlˈoʊ"))
        val result = p.phonemize("hello")
        assertEquals("həlˈoʊ", result)
    }

    @Test
    fun `fallback IPA preferred over grapheme rules for contractions`() = runBlocking {
        val p = KokoroPhonemizer(dictWith())
        // "i'm" hits FALLBACK_IPA, not graphemeToPhoneme.
        val result = p.phonemize("I'm")
        assertEquals("ˈaɪm", result)
    }

    @Test
    fun `short 1-3 letter OOV still spelled letter by letter`() = runBlocking {
        val p = KokoroPhonemizer(dictWith())
        // "xyz" is 3 letters — graphemeToPhoneme bypassed (likely an
        // acronym/ID), letter-spell takes over.
        val result = p.phonemize("xyz")
        assertNotNull(result)
        // Letter spell uses spaces between letter names.
        assertTrue("expected spaced letter names — got: $result", result!!.contains(" "))
    }

    @Test
    fun `digraph ng pronounced as single phoneme`() = runBlocking {
        val p = KokoroPhonemizer(dictWith())
        val result = p.phonemize("Wrangler")
        assertNotNull(result)
        // 'wr' → ɹ, then 'a' → æ, 'ng' → ŋ, 'l' → l, 'er' → ɜː
        assertTrue("expected ŋ from 'ng'", result!!.contains("ŋ"))
        // 'wr' → silent w, just /ɹ/
        assertFalse("'w' should be silenced by 'wr' digraph", result.startsWith("w"))
    }

    @Test
    fun `digraph th pronounced as theta`() = runBlocking {
        val p = KokoroPhonemizer(dictWith())
        val result = p.phonemize("Thorne")  // pseudo-name with 'th'
        assertNotNull(result)
        assertTrue("expected θ from 'th'", result!!.contains("θ"))
    }

    @Test
    fun `multi-word OOV preserves spacing between tokens`() = runBlocking {
        val p = KokoroPhonemizer(dictWith())
        val result = p.phonemize("Pringtok Thorvex")
        assertNotNull(result)
        // Two grapheme-phonemized tokens separated by a space.
        assertEquals(1, result!!.count { it == ' ' })
    }

    @Test
    fun `mixed dict-and-OOV reads correctly`() = runBlocking {
        val p = KokoroPhonemizer(dictWith("hello" to "həlˈoʊ"))
        val result = p.phonemize("hello Pringtok")
        assertNotNull(result)
        assertTrue("expected 'hello' phonemes", result!!.contains("həlˈoʊ"))
        assertTrue("expected ŋ from 'Pringtok'", result.contains("ŋ"))
    }
}
