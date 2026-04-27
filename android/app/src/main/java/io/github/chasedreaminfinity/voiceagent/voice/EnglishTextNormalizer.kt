package io.github.chasedreaminfinity.voiceagent.voice

/**
 * Converts free-form English text into a form Kokoro will pronounce
 * sensibly. Kokoro speaks the literal grapheme stream — `$5.99` comes out
 * as "dollar sign five point nine nine" — so we expand digits, currencies,
 * abbreviations, and a small handful of symbols into spelled-out words
 * before phonemization.
 *
 * Pure Kotlin (no Android, no ICU). The number-words primitive is
 * hand-rolled — fewer dependencies and a tighter unit-test loop than
 * pulling ICU4J onto the runtime classpath. Coverage caps at trillions,
 * which exceeds anything we'd reasonably hit in chat.
 *
 * Scope is deliberately conservative — we'd rather have a sentence the
 * model handles cleanly than aggressive normalization that breaks edge
 * cases. Run **only** for [KokoroTtsEngine]; Android `TextToSpeech` does
 * its own normalization and would double-expand if we pre-processed.
 */
object EnglishTextNormalizer {

    fun normalize(text: String): String {
        if (text.isBlank()) return ""
        var s = text

        // 0a) Per-line markdown markers (headings, bullet lists, numbered
        //     lists). Done first so the digit in "1. " doesn't get
        //     cardinalized by the cardinal rule below.
        s = s.split('\n').joinToString(" ") { line ->
            line.replace(LINE_HEADING, "")
                .replace(LINE_BULLET, "")
                .replace(LINE_NUMBERED, "")
        }

        // 0b) Markdown link `[label](url)` → just the label. Done before
        //     URL expansion (which would otherwise read out the URL).
        s = MD_LINK.replace(s) { it.groupValues[1] }

        // 0c) Inline markdown emphasis markers — bold/italic/code. We just
        //     drop the marker characters; pairing isn't enforced because
        //     Gemma sometimes emits unbalanced markers, and we always
        //     prefer "lose the marker, keep the word" to "drop the word".
        s = s.replace('*', ' ').replace('`', ' ')
        // Underscore is risky to drop blindly (snake_case identifiers); only
        // strip when used in standalone _italic_ pairs.
        s = MD_UNDERSCORE_PAIR.replace(s) { it.groupValues[1] }

        // # marker character (heading) — at this point only stragglers
        // remain; remap to "number " is wrong for those. Keep "#" only when
        // it's a number-prefix like "#1" (handled by symbol rule below).

        // 1) URLs — capture the whole URL before dots inside it get
        //    consumed by the abbreviation/decimal rules.
        s = URL_REGEX.replace(s) { match ->
            val raw = match.value
            raw.replace(Regex("^https?://"), "")
                .replace("/", " slash ")
                .replace(".", " dot ")
                .replace(":", " colon ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        // 2) Emails — same idea, before @ gets remapped to "at" globally.
        s = EMAIL_REGEX.replace(s) { match ->
            match.value.replace("@", " at ").replace(".", " dot ")
        }

        // 3) Currencies (USD/EUR/GBP). Order: most specific symbol first.
        s = CURRENCY_USD.replace(s, ::expandUsd)
        s = CURRENCY_EUR.replace(s) { m -> expandCurrency(m.groupValues[1], "euros", "cents") }
        s = CURRENCY_GBP.replace(s) { m -> expandCurrency(m.groupValues[1], "pounds", "pence") }

        // 4) Degree (°C / °F) — done before percent / unit / cardinal so the
        //    digits and the ° glyph go together.
        s = DEGREE_REGEX.replace(s, ::expandDegree)

        // 5) Percent — "50%" → "fifty percent"
        s = PERCENT_REGEX.replace(s) { m ->
            val n = m.groupValues[1]
            "${spellNumber(n)} percent"
        }

        // 6) Units (kg, km, lb, mph, etc.) — must run before the bare
        //    integer rule so "5kg" doesn't become "fivekg".
        s = UNIT_REGEX.replace(s, ::expandUnit)

        // 7) Times — "5:30 PM", "5:00", "12:45 am"
        s = TIME_REGEX.replace(s, ::expandTime)

        // 8) Abbreviations (case-sensitive prefix; require a word boundary
        //    after the period to avoid mangling "St." in "St.Louis-style"
        //    weirdness — we accept ambiguity for "St." and treat it as
        //    "Saint" when followed by a capital, "Street" otherwise).
        //    Run BEFORE cardinals so "No. 5" expands to "number 5" before
        //    "5" is cardinalized to "five" (otherwise "No." has no digit
        //    to anchor against and the rule misses).
        s = expandAbbreviations(s)

        // 9) Years (4-digit, plausible-year window). Done before generic
        //    cardinals so "2026" reads "twenty twenty six", not "two thousand
        //    twenty six". Safe boundary: 1500..2099. Outside that range,
        //    fall through to the cardinal rule below.
        s = YEAR_REGEX.replace(s, ::expandYear)

        // 10) Ordinals — "1st", "2nd", "21st"
        s = ORDINAL_REGEX.replace(s) { m -> spellOrdinal(m.groupValues[1].toLong()) }

        // 11) Cardinals — bare integers and simple decimals. Comma
        //     thousands-separator stripped first.
        s = NUMBER_WITH_COMMAS.replace(s) { m -> m.value.replace(",", "") }
        s = DECIMAL_REGEX.replace(s) { m ->
            val whole = m.groupValues[1]
            val frac = m.groupValues[2]
            val wholeWords = if (whole.isEmpty() || whole == "-") "zero" else spellNumber(whole)
            val fracWords = frac.map { digitName(it.digitToInt()) }.joinToString(" ")
            val sign = if (whole.startsWith("-")) "negative " else ""
            val cleanWhole = if (whole.startsWith("-")) spellNumber(whole.removePrefix("-")) else wholeWords
            "$sign$cleanWhole point $fracWords"
        }
        s = INTEGER_REGEX.replace(s) { m -> spellNumber(m.value) }

        // 12) Possessives — "Bob's" → "Bob s". The dict has no apostrophe
        //     forms; splitting at the apostrophe lets the noun + the /z/
        //     sound both phonemize. (Phonemizer fallback table covers
        //     common pronoun contractions like "I'm" / "don't" — see
        //     KokoroPhonemizer.FALLBACK_IPA. This rule handles the
        //     productive possessive case that the fallback can't enumerate.)
        s = POSSESSIVE_REGEX.replace(s) { m -> "${m.groupValues[1]} s" }

        // 13) Acronyms — runs of 3+ uppercase letters not in the pronounce-as-word
        //     whitelist get spelled out letter by letter.
        s = ACRONYM_REGEX.replace(s) { m ->
            val token = m.value
            if (token in PRONOUNCED_ACRONYMS) token else token.toCharArray().joinToString(" ")
        }

        // 14) Stray symbols.
        s = s.replace("&", " and ")
        s = s.replace("@", " at ")
        s = s.replace("#", " number ")
        s = s.replace("+", " plus ")
        s = s.replace("=", " equals ")

        // Whitespace cleanup.
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    // ---------------------- regexes ----------------------

    // Markdown — line-level
    private val LINE_HEADING = Regex("""^\s*#+\s+""")
    private val LINE_BULLET = Regex("""^\s*[-*]\s+""")
    private val LINE_NUMBERED = Regex("""^\s*\d+\.\s+""")

    // Markdown — inline
    private val MD_LINK = Regex("""\[([^\]]+)\]\([^)]+\)""")
    // Match a balanced underscore pair around a non-whitespace span — avoids
    // mangling snake_case identifiers (which contain mid-word underscores).
    private val MD_UNDERSCORE_PAIR = Regex("""(?<![A-Za-z0-9])_([^_\s]+)_(?![A-Za-z0-9])""")

    private val URL_REGEX = Regex("""https?://\S+""")
    private val EMAIL_REGEX = Regex("""\b[\w.+-]+@[\w-]+(?:\.[\w-]+)+\b""")

    // Currency: optional negative, integer, optional fractional .XX (1-2 digits).
    private val CURRENCY_USD = Regex("""\$(-?\d+(?:\.\d{1,2})?)""")
    private val CURRENCY_EUR = Regex("""€(-?\d+(?:\.\d{1,2})?)""")
    private val CURRENCY_GBP = Regex("""£(-?\d+(?:\.\d{1,2})?)""")

    private val PERCENT_REGEX = Regex("""(-?\d+(?:\.\d+)?)%""")
    private val DEGREE_REGEX = Regex("""(-?\d+(?:\.\d+)?)\s*°([CF])""")
    // Common units. Order matters: longer units first ("mph" before "m") so
    // we don't half-match. We require a word boundary after the unit so
    // "5kg" matches but "5kgs" doesn't accidentally trip a half-rule.
    private val UNIT_REGEX = Regex("""(-?\d+(?:\.\d+)?)\s*(mph|kph|kg|km|cm|mm|lbs|lb|ft|mi)\b""")
    private val POSSESSIVE_REGEX = Regex("""\b([A-Za-z]+)'s\b""")
    private val TIME_REGEX = Regex("""\b(\d{1,2}):(\d{2})(?:\s?([AaPp][Mm]))?\b""")

    // Plausible-year window. Must be exactly 4 digits and not adjacent to
    // letters (so "20262 widgets" or part of an alphanumeric ID doesn't trip it).
    private val YEAR_REGEX = Regex("""(?<![\w-])(1[5-9]\d{2}|20\d{2})(?![\w-])""")

    private val ORDINAL_REGEX = Regex("""\b(\d+)(?:st|nd|rd|th)\b""")
    private val NUMBER_WITH_COMMAS = Regex("""\b\d{1,3}(?:,\d{3})+\b""")
    private val DECIMAL_REGEX = Regex("""(-?\d*)\.(\d+)""")
    private val INTEGER_REGEX = Regex("""-?\d+""")
    private val ACRONYM_REGEX = Regex("""\b[A-Z]{3,}\b""")

    // Pronounce-as-word whitelist for acronyms — extend as needed.
    private val PRONOUNCED_ACRONYMS = setOf(
        "NASA", "NATO", "UNESCO", "UNICEF", "AIDS", "RADAR", "LASER", "SCUBA",
    )

    // Abbreviation expansion — order matters (longer first) to avoid prefix
    // confusion. Case-sensitive on the leading letter so we don't expand
    // sentence-internal "dr." (lowercase, rare) — keeps the rule tight.
    private val ABBREVIATIONS = listOf(
        // Latin phrases first so "e.g." doesn't trip the trailing-period rules.
        Regex("""\be\.g\.""") to "for example",
        Regex("""\bi\.e\.""") to "that is",
        Regex("""\betc\.""") to "etcetera",
        Regex("""\bvs\.""") to "versus",
        // Honorifics
        Regex("""\bMrs\.""") to "Misses",
        Regex("""\bMr\.""") to "Mister",
        Regex("""\bMs\.""") to "Miz",
        Regex("""\bDr\.""") to "Doctor",
        Regex("""\bJr\.""") to "Junior",
        Regex("""\bSr\.""") to "Senior",
        // Business / corporate
        Regex("""\bCorp\.""") to "Corporation",
        Regex("""\bInc\.""") to "Incorporated",
        Regex("""\bLtd\.""") to "Limited",
        Regex("""\bCo\.""") to "Company",
        Regex("""\bNo\.\s*(?=\d)""") to "number ",  // "No. 5" → "number 5"
        // Address abbreviations
        Regex("""\bAve\.""") to "Avenue",
        Regex("""\bBlvd\.""") to "Boulevard",
        Regex("""\bRd\.""") to "Road",
        Regex("""\bSt\.(?=\s+[A-Z])""") to "Saint",  // "St. James"
        Regex("""\bSt\.""") to "Street",            // fallback
    )

    private fun expandAbbreviations(input: String): String {
        var out = input
        for ((re, repl) in ABBREVIATIONS) out = re.replace(out, repl)
        return out
    }

    // ---------------------- expanders ----------------------

    private fun expandUsd(match: MatchResult): String =
        expandCurrency(match.groupValues[1], "dollars", "cents")

    private fun expandDegree(match: MatchResult): String {
        val num = match.groupValues[1]
        val scale = match.groupValues[2]
        val name = if (scale == "C") "Celsius" else "Fahrenheit"
        return "${spellNumber(num)} degrees $name"
    }

    private fun expandUnit(match: MatchResult): String {
        val numStr = match.groupValues[1]
        val unit = match.groupValues[2]
        val singular = numStr.removePrefix("-") == "1"
        val word = when (unit) {
            "kg" -> if (singular) "kilogram" else "kilograms"
            "km" -> if (singular) "kilometer" else "kilometers"
            "cm" -> if (singular) "centimeter" else "centimeters"
            "mm" -> if (singular) "millimeter" else "millimeters"
            "lb", "lbs" -> if (singular) "pound" else "pounds"
            "mph" -> "miles per hour"
            "kph" -> "kilometers per hour"
            "ft" -> if (singular) "foot" else "feet"
            "mi" -> if (singular) "mile" else "miles"
            else -> unit
        }
        return "${spellNumber(numStr)} $word"
    }

    private fun expandCurrency(amount: String, major: String, minor: String): String {
        val negative = amount.startsWith("-")
        val abs = amount.removePrefix("-")
        val parts = abs.split(".")
        val whole = parts[0].ifEmpty { "0" }
        val frac = if (parts.size == 2) parts[1].padEnd(2, '0').take(2) else "00"
        val wholeNum = whole.toLong()
        val fracNum = frac.toInt()
        val majorWord = if (wholeNum == 1L) major.dropLast(1) else major  // "one dollar" / "two dollars"
        val minorWord = if (fracNum == 1) minor.dropLast(1) else minor    // "one cent" / "fifty cents"
        val prefix = if (negative) "negative " else ""
        return when {
            fracNum == 0 -> "$prefix${spellNumber(whole)} $majorWord"
            wholeNum == 0L -> "$prefix${spellNumber(frac)} $minorWord"
            else -> "$prefix${spellNumber(whole)} $majorWord and ${spellNumber(frac)} $minorWord"
        }
    }

    private fun expandTime(match: MatchResult): String {
        val hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].toInt()
        val ampmRaw = match.groupValues[3]
        val hourWords = spellNumber(hour.toLong().toString())
        val core = when (minute) {
            0 -> "$hourWords o'clock"
            in 1..9 -> "$hourWords oh ${spellNumber(minute.toLong().toString())}"
            else -> "$hourWords ${spellNumber(minute.toLong().toString())}"
        }
        val ampmSuffix = when (ampmRaw.lowercase()) {
            "am" -> " AM"
            "pm" -> " PM"
            else -> ""
        }
        return core + ampmSuffix
    }

    private fun expandYear(match: MatchResult): String {
        val year = match.value.toInt()
        // 2000–2009 → "two thousand", "two thousand one", … "two thousand nine"
        if (year in 2000..2009) {
            return if (year == 2000) "two thousand"
            else "two thousand ${spellNumber((year - 2000).toLong().toString())}"
        }
        // Otherwise pair-spell. "1987" → "nineteen eighty seven". "2026" → "twenty twenty six".
        val high = year / 100
        val low = year % 100
        val highWords = spellNumber(high.toLong().toString())
        val lowWords = when {
            low == 0 -> "hundred"   // e.g. 1900 → "nineteen hundred"
            low < 10 -> "oh ${spellNumber(low.toLong().toString())}"  // 1907 → "nineteen oh seven"
            else -> spellNumber(low.toLong().toString())
        }
        return "$highWords $lowWords"
    }

    // ---------------------- number → words ----------------------

    private val ONES = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen",
        "sixteen", "seventeen", "eighteen", "nineteen",
    )
    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
    )

    private fun digitName(d: Int): String = ONES[d]

    /** Cardinal spell-out for non-negative integers up to 10^12. */
    fun spellNumber(numericString: String): String {
        val negative = numericString.startsWith("-")
        val abs = numericString.removePrefix("-").trimStart('0').ifEmpty { "0" }
        val n = abs.toLongOrNull() ?: return numericString
        val core = if (n == 0L) "zero" else spellLong(n)
        return if (negative) "negative $core" else core
    }

    private fun spellLong(n: Long): String {
        if (n == 0L) return ""
        if (n < 0) return "negative " + spellLong(-n)
        val parts = mutableListOf<String>()
        val units = listOf(
            1_000_000_000_000L to "trillion",
            1_000_000_000L to "billion",
            1_000_000L to "million",
            1_000L to "thousand",
            1L to "",
        )
        var rest = n
        for ((unit, name) in units) {
            if (rest >= unit) {
                val count = rest / unit
                rest %= unit
                val phrase = spellUnder1000(count)
                parts += if (name.isEmpty()) phrase else "$phrase $name"
            }
        }
        return parts.joinToString(" ").trim()
    }

    private fun spellUnder1000(n: Long): String {
        require(n in 0L..999L)
        if (n == 0L) return ""
        val hundred = (n / 100).toInt()
        val rem = (n % 100).toInt()
        val sb = StringBuilder()
        if (hundred > 0) sb.append(ONES[hundred]).append(" hundred")
        if (rem > 0) {
            if (sb.isNotEmpty()) sb.append(' ')
            if (rem < 20) sb.append(ONES[rem])
            else {
                sb.append(TENS[rem / 10])
                if (rem % 10 != 0) sb.append('-').append(ONES[rem % 10])
            }
        }
        return sb.toString()
    }

    private val ORDINAL_REPLACEMENTS = mapOf(
        "one" to "first", "two" to "second", "three" to "third",
        "five" to "fifth", "eight" to "eighth", "nine" to "ninth",
        "twelve" to "twelfth",
    )

    fun spellOrdinal(n: Long): String {
        val cardinal = spellLong(n)
        // Ordinal modifies only the final word.
        val parts = cardinal.split(' ').toMutableList()
        if (parts.isEmpty() || cardinal.isEmpty()) return "zeroth"
        val last = parts.last()
        // Hyphenated final like "twenty-one" — modify just the last segment.
        if ('-' in last) {
            val (a, b) = last.split('-', limit = 2)
            val transformed = ORDINAL_REPLACEMENTS[b] ?: ordinalSuffix(b)
            parts[parts.size - 1] = "$a-$transformed"
        } else {
            parts[parts.size - 1] = ORDINAL_REPLACEMENTS[last] ?: ordinalSuffix(last)
        }
        return parts.joinToString(" ")
    }

    private fun ordinalSuffix(word: String): String = when {
        word.endsWith("y") -> word.dropLast(1) + "ieth"   // "twenty" → "twentieth"
        else -> word + "th"
    }
}
