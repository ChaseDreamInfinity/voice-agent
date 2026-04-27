package io.github.chasedreaminfinity.voiceagent.voice

import org.junit.Assert.*
import org.junit.Test

class EnglishTextNormalizerTest {

    private fun n(input: String) = EnglishTextNormalizer.normalize(input)

    // ----- Cardinals -----

    @Test
    fun `cardinal zero`() = assertEquals("zero", n("0"))

    @Test
    fun `cardinal under twenty`() = assertEquals("nineteen", n("19"))

    @Test
    fun `cardinal tens hyphenated`() = assertEquals("twenty-one", n("21"))

    @Test
    fun `cardinal hundreds`() = assertEquals("three hundred forty-two", n("342"))

    @Test
    fun `cardinal thousands`() = assertEquals("five thousand seventy-eight", n("5078"))

    @Test
    fun `cardinal with comma separators`() =
        assertEquals("one million two hundred thirty-four thousand", n("1,234,000"))

    @Test
    fun `negative cardinal`() = assertEquals("negative seven", n("-7"))

    // ----- Decimals -----

    @Test
    fun `decimal whole and frac`() = assertEquals("three point one four", n("3.14"))

    @Test
    fun `decimal less than one`() = assertEquals("zero point five", n("0.5"))

    // ----- Ordinals -----

    @Test
    fun `ordinal first`() = assertEquals("the first day", n("the 1st day"))

    @Test
    fun `ordinal twenty first`() = assertEquals("twenty-first", n("21st"))

    @Test
    fun `ordinal twentieth`() = assertEquals("twentieth", n("20th"))

    @Test
    fun `ordinal twelfth`() = assertEquals("twelfth", n("12th"))

    // ----- Currencies -----

    @Test
    fun `usd dollars only`() = assertEquals("five dollars", n("$5"))

    @Test
    fun `usd dollar singular`() = assertEquals("one dollar", n("$1"))

    @Test
    fun `usd dollars and cents`() =
        assertEquals("five dollars and ninety-nine cents", n("$5.99"))

    @Test
    fun `usd cents only`() =
        assertEquals("seventy-five cents", n("$0.75"))

    @Test
    fun `eur and gbp`() {
        assertEquals("ten euros", n("€10"))
        assertEquals("two pounds and fifty pence", n("£2.50"))
    }

    // ----- Percent -----

    @Test
    fun `percent integer`() = assertEquals("fifty percent", n("50%"))

    @Test
    fun `percent decimal`() = assertEquals("ninety-nine point nine percent", n("99.9%"))

    // ----- Times -----

    @Test
    fun `time on the hour`() = assertEquals("five o'clock", n("5:00"))

    @Test
    fun `time with am`() = assertEquals("seven oh five AM", n("7:05 am"))

    @Test
    fun `time pm half hour`() = assertEquals("five thirty PM", n("5:30 PM"))

    // ----- Years -----

    @Test
    fun `year twenty twenty six`() =
        assertEquals("the year twenty twenty-six", n("the year 2026"))

    @Test
    fun `year nineteen eighty seven`() =
        assertEquals("born in nineteen eighty-seven", n("born in 1987"))

    @Test
    fun `year two thousand`() = assertEquals("in the year two thousand", n("in the year 2000"))

    @Test
    fun `year two thousand five`() = assertEquals("two thousand five", n("2005"))

    @Test
    fun `year nineteen hundred`() = assertEquals("nineteen hundred", n("1900"))

    // ----- Abbreviations -----

    @Test
    fun `Dr expansion`() = assertEquals("Doctor Smith", n("Dr. Smith"))

    @Test
    fun `Mrs expansion`() = assertEquals("Misses Davis", n("Mrs. Davis"))

    @Test
    fun `St as Saint before capital`() = assertEquals("Saint James Hospital", n("St. James Hospital"))

    @Test
    fun `etc expansion`() = assertEquals("apples, oranges, etcetera", n("apples, oranges, etc."))

    // ----- URLs and emails -----

    @Test
    fun `url drops scheme expands dots`() =
        assertEquals("see example dot com slash docs", n("see https://example.com/docs"))

    @Test
    fun `email expansion`() =
        assertEquals("contact foo at bar dot com", n("contact foo@bar.com"))

    // ----- Acronyms -----

    @Test
    fun `acronym spelled out`() = assertEquals("the H T M L spec", n("the HTML spec"))

    @Test
    fun `acronym pronounced as word`() = assertEquals("NASA launch", n("NASA launch"))

    // ----- Symbols -----

    @Test
    fun `symbols expanded`() {
        assertEquals("rock and roll", n("rock & roll"))
        assertEquals("number one", n("#1"))
        assertEquals("two plus two equals four", n("2 + 2 = 4"))
    }

    // ----- Edge cases -----

    @Test
    fun `empty input untouched`() = assertEquals("", n(""))

    @Test
    fun `whitespace untouched`() = assertEquals("", n("   "))

    @Test
    fun `idempotent on plain prose`() {
        val plain = "Hello there how are you doing today"
        assertEquals(plain, n(plain))
    }

    @Test
    fun `composition currency in sentence`() {
        assertEquals(
            "the price is five dollars and ninety-nine cents please",
            n("the price is $5.99 please"),
        )
    }
}
