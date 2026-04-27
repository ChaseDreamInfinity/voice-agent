package io.github.chasedreaminfinity.voiceagent.voice

import org.junit.Assert.*
import org.junit.Test

/**
 * Realistic-output coverage for [EnglishTextNormalizer]. The unit
 * happy-path tests in `EnglishTextNormalizerTest` lock down individual
 * regex rules; this file exercises the kinds of strings Gemma actually
 * emits in voice-conversation replies — markdown emphasis, headings,
 * bullet lists, link labels, possessives, common business
 * abbreviations, units. Each assertion targets behavior that Kokoro's
 * downstream phonemizer cannot recover from on its own (the dict has no
 * markdown / unit / possessive entries — see KokoroPhonemizer).
 */
class EnglishNormalizerRealisticTest {

    private fun n(s: String) = EnglishTextNormalizer.normalize(s)

    // ----- Markdown emphasis (Gemma loves these) -----

    @Test
    fun `markdown bold double asterisks stripped`() {
        assertEquals("Hello world", n("**Hello world**"))
        assertEquals("This is important and good", n("This is **important** and good"))
    }

    @Test
    fun `markdown italic single asterisks stripped`() {
        assertEquals("note this", n("*note* this"))
        assertEquals("a really fast result", n("a *really* fast result"))
    }

    @Test
    fun `markdown italic underscores stripped`() {
        assertEquals("this is italic text", n("this is _italic_ text"))
    }

    @Test
    fun `markdown inline code backticks stripped`() {
        assertEquals("call the function method", n("call the `function` method"))
    }

    @Test
    fun `markdown headings hash stripped`() {
        assertEquals("Section title", n("# Section title"))
        assertEquals("Sub-section", n("## Sub-section"))
        assertEquals("Section title", n("### Section title"))
    }

    @Test
    fun `markdown bullet hyphen at line start stripped`() {
        // Gemma emits these as "- first item" with newlines between them.
        // The TTS path joins lines into a single utterance; we just want
        // the leading "- " gone so we don't say "dash first item".
        assertEquals("first item", n("- first item"))
        assertEquals("primary point", n("* primary point"))
    }

    @Test
    fun `markdown numbered list dot prefix stripped`() {
        assertEquals("first step", n("1. first step"))
        assertEquals("tenth thing", n("10. tenth thing"))
    }

    @Test
    fun `markdown link label kept url dropped`() {
        assertEquals("see the docs for more", n("see the [docs](https://example.com) for more"))
    }

    // ----- Possessives -----

    @Test
    fun `simple possessive becomes word plus s`() {
        // We expand "Bob's" → "Bob s" so the dict can pronounce both
        // pieces; phonemizer will produce reasonable output.
        assertEquals("Bob s house", n("Bob's house"))
    }

    @Test
    fun `time-of-day possessive`() {
        assertEquals("today s weather", n("today's weather"))
    }

    // ----- More abbreviations -----

    @Test
    fun `Inc abbreviation`() = assertEquals("Acme Incorporated", n("Acme Inc."))

    @Test
    fun `Co and Ltd abbreviations`() {
        assertEquals("Smith and Company", n("Smith & Co."))
        assertEquals("Acme Limited", n("Acme Ltd."))
    }

    @Test
    fun `No abbreviation as number`() = assertEquals("number five", n("No. 5"))

    @Test
    fun `Jr and Sr abbreviations`() {
        assertEquals("Smith Junior", n("Smith Jr."))
        assertEquals("Smith Senior", n("Smith Sr."))
    }

    // ----- Units -----

    @Test
    fun `kg unit spelled out`() = assertEquals("five kilograms", n("5kg"))

    @Test
    fun `km unit`() = assertEquals("ten kilometers", n("10km"))

    @Test
    fun `lb unit singular and plural`() {
        assertEquals("one pound", n("1lb"))
        assertEquals("five pounds", n("5lb"))
    }

    @Test
    fun `mph unit`() = assertEquals("sixty miles per hour", n("60mph"))

    // ----- Realistic compositions -----

    @Test
    fun `realistic Gemma reply with bold and number`() {
        assertEquals(
            "The temperature is twenty-five degrees Celsius today",
            n("The temperature is **25°C** today").replace("°C", "degrees Celsius"),
        )
    }

    @Test
    fun `realistic markdown heading with content`() {
        // After stripping the "## " prefix the rest reads as plain prose.
        assertEquals("Important note please read carefully", n("## Important note\nplease read carefully"))
    }

    @Test
    fun `markdown survives mixed with currency and percent`() {
        // Comma + colon are kept as prosody hints — Kokoro's vocab
        // includes them and they affect speech timing. Only the * markers
        // are stripped.
        assertEquals(
            "Sale today : five dollars off, twenty percent discount",
            n("**Sale today**: $5 off, 20% discount"),
        )
    }

    @Test
    fun `idempotent on plain prose remains unchanged`() {
        val plain = "This is a simple sentence with no special formatting"
        assertEquals(plain, n(plain))
    }
}
