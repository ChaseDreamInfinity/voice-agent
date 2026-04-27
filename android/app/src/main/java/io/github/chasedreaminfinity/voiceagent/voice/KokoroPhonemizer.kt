package io.github.chasedreaminfinity.voiceagent.voice

import android.util.Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * G2P (grapheme-to-phoneme) for English via dictionary lookup. Uses
 * `phoneme_dict.json` from `lookbe/open-phonemizer-onnx` (or any
 * compatible word → IPA dictionary keyed by language). Pushed to the
 * device via `adb push`, mirroring the encoder + Kokoro file delivery
 * pattern. See README.
 *
 * A pure dictionary-based phonemizer is dramatically simpler than wiring
 * a DeepPhonemizer-style ONNX session and works reliably for the long
 * tail of common English (the published dict covers ~125k+ words). OOV
 * words are skipped silently — `Log.d`-traced when they occur, but the
 * sentence still produces audio for the parts the dict knows. We can
 * always layer a neural fallback later if OOV becomes a real concern.
 *
 * Loading is **lazy on first phonemize call** and **fail-open**: missing
 * file → `phonemize()` returns null → [KokoroTtsEngine] init failure →
 * routing layer falls back to system TTS for English.
 *
 * Threading: `phonemize` runs on `Dispatchers.IO`; the dict map is
 * immutable after load, so no per-call locking is needed.
 */
class KokoroPhonemizer(private val phonemeDictFile: File) {

    private val mutex = Mutex()
    @Volatile private var loadAttempted = false
    @Volatile private var dict: Map<String, String>? = null

    suspend fun phonemize(text: String): String? = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext ""
        if (!ensureLoaded()) return@withContext null
        val d = dict ?: return@withContext null
        val sb = StringBuilder()
        // Whitespace tokenize, strip leading/trailing punctuation per token.
        // Punctuation between phonemes is preserved separately so prosody
        // hints like "." / "," / "?" make it through to Kokoro's vocab.
        // Unicode curly quotes are normalized to ASCII so the fallback
        // contraction table matches.
        val normalized = text
            .replace('’', '\'')
            .replace('‘', '\'')
            .replace('“', '"')
            .replace('”', '"')
        for (raw in TOKEN_SPLIT.split(normalized)) {
            if (raw.isEmpty()) continue
            val (leading, core, trailing) = stripPunctuation(raw)
            if (sb.isNotEmpty() && leading.isEmpty() && core.isNotEmpty()) sb.append(' ')
            sb.append(leading)
            if (core.isNotEmpty()) {
                val word = core.lowercase()
                // Lookup order:
                //   1. dict           — exact match (~275k common English words)
                //   2. FALLBACK_IPA   — contractions and the bare letter "i"
                //   3. graphemeToPhoneme — letter-cluster heuristic for proper
                //      nouns (gives "Pringtok" → /pɹɪŋtɑk/ instead of "P R I N G T O K")
                //   4. spellLetterByLetter — last resort for short / mostly-non-alpha
                //      tokens (3-letter ID strings, model numbers, etc.)
                val ipa = d[word]
                    ?: FALLBACK_IPA[word]
                    ?: graphemeToPhoneme(word)
                    ?: spellLetterByLetter(word)
                if (ipa != null) {
                    sb.append(ipa)
                } else {
                    Log.d(TAG, "OOV word skipped: '$word'")
                }
            }
            sb.append(trailing)
        }
        sb.toString()
    }

    /**
     * Convert an OOV word to approximate IPA via grapheme-to-phoneme
     * rules. Walks left-to-right, matching 2-letter digraphs first
     * (`ng` → /ŋ/, `sh` → /ʃ/) before falling back to single-letter
     * mappings. Output won't match a fluent speaker's pronunciation but
     * it sounds like a *word* rather than a sequence of spelled letters,
     * which is what the user asks for when an unknown name comes up.
     *
     * Returns null if the word is shorter than [GRAPHEME_MIN_LEN] (so we
     * fall through to letter-spell for likely acronyms / IDs) or if no
     * rule matches at all (would never happen with the current tables,
     * but keeps the contract honest).
     */
    private fun graphemeToPhoneme(word: String): String? {
        if (word.length < GRAPHEME_MIN_LEN) return null
        val sb = StringBuilder()
        var i = 0
        var matchedAny = false
        while (i < word.length) {
            // Try a 2-letter digraph first.
            if (i < word.length - 1) {
                val pair = word.substring(i, i + 2)
                val ipa = DIGRAPHS[pair]
                if (ipa != null) {
                    sb.append(ipa)
                    i += 2
                    matchedAny = true
                    continue
                }
            }
            val ipa = SINGLE_LETTERS[word[i]]
            if (ipa != null) {
                sb.append(ipa)
                matchedAny = true
            }
            i++
        }
        return if (matchedAny) sb.toString() else null
    }

    /**
     * Spell an OOV word letter by letter. Reserved for short tokens
     * (acronyms / model numbers) where the grapheme-to-phoneme heuristic
     * doesn't apply. Returns null if the token has no a-z chars at all.
     */
    private fun spellLetterByLetter(word: String): String? {
        val sb = StringBuilder()
        var any = false
        for (ch in word) {
            val ipa = LETTER_IPA[ch.lowercaseChar()] ?: continue
            if (any) sb.append(' ')
            sb.append(ipa)
            any = true
        }
        return if (any) sb.toString() else null
    }

    private suspend fun ensureLoaded(): Boolean = mutex.withLock {
        if (dict != null) return@withLock true
        if (loadAttempted) return@withLock false
        loadAttempted = true
        if (!phonemeDictFile.exists() || !phonemeDictFile.canRead()) {
            Log.w(
                TAG,
                "phoneme dict missing or unreadable at ${phonemeDictFile.absolutePath}; " +
                    "Kokoro will be disabled. Push it via adb (see README).",
            )
            return@withLock false
        }
        try {
            val raw = phonemeDictFile.readText()
            val root = Json.parseToJsonElement(raw) as? JsonObject ?: run {
                Log.w(TAG, "phoneme dict is not a JSON object")
                return@withLock false
            }
            // Top-level shape: { "en_us": { word: ipa, ... }, ... }
            val langBlock = (root["en_us"] as? JsonObject)
                ?: (root["en-us"] as? JsonObject)
                ?: (root["en"] as? JsonObject)
                ?: (root.values.firstOrNull() as? JsonObject)
                ?: run {
                    Log.w(TAG, "phoneme dict has no recognizable language block")
                    return@withLock false
                }
            val map = HashMap<String, String>(langBlock.size)
            for ((word, ipaElement) in langBlock) {
                val ipa = (ipaElement as? JsonPrimitive)?.content ?: continue
                map[word] = ipa
            }
            if (map.isEmpty()) {
                Log.w(TAG, "phoneme dict parsed empty")
                return@withLock false
            }
            dict = map
            Log.i(TAG, "phoneme dict loaded: ${map.size} entries")
            true
        } catch (e: Exception) {
            Log.w(TAG, "phoneme dict parse failed", e)
            false
        }
    }

    fun close() {
        dict = null
    }

    companion object {
        private const val TAG = "KokoroPhonemizer"
        private val TOKEN_SPLIT = Regex("\\s+")
        private val PUNCT_CHARS = setOf(
            '.', ',', '!', '?', ';', ':', '"', '\'', '(', ')', '[', ']', '—', '…',
        )

        /**
         * Phoneme fallbacks for common English words / contractions that
         * the lookbe phoneme dict doesn't ship (it has ~275k words but
         * **zero** apostrophe-containing forms and no single-letter "i").
         * These IPA strings use Kokoro's vocab — script `ɡ` (U+0261) for
         * the voiced velar plosive, etc. — so they tokenize cleanly.
         *
         * Without this table, a casual sentence like "I'm not sure I can"
         * has every other word dropped silently. With it, conversational
         * English plays back faithfully.
         */
        private val FALLBACK_IPA: Map<String, String> = mapOf(
            // Bare pronoun "I"
            "i" to "ˈaɪ",

            // First-person contractions
            "i'm" to "ˈaɪm",
            "i'll" to "ˈaɪl",
            "i'd" to "ˈaɪd",
            "i've" to "ˈaɪv",

            // Second-person
            "you're" to "jˈʊɹ",
            "you'll" to "jˈuːl",
            "you'd" to "jˈuːd",
            "you've" to "jˈuːv",

            // Third-person
            "he's" to "hˈiːz",
            "he'll" to "hˈiːl",
            "he'd" to "hˈiːd",
            "she's" to "ʃˈiːz",
            "she'll" to "ʃˈiːl",
            "she'd" to "ʃˈiːd",
            "it's" to "ˈɪts",
            "it'll" to "ˈɪɾəl",
            "it'd" to "ˈɪɾəd",

            // Plural
            "we're" to "wˈɪɹ",
            "we'll" to "wˈiːl",
            "we'd" to "wˈiːd",
            "we've" to "wˈiːv",
            "they're" to "ðˈɛɹ",
            "they'll" to "ðˈeɪl",
            "they'd" to "ðˈeɪd",
            "they've" to "ðˈeɪv",

            // Demonstratives + question words
            "that's" to "ðˈæts",
            "what's" to "wˈʌts",
            "where's" to "wˈɛɹz",
            "there's" to "ðˈɛɹz",
            "here's" to "hˈɪɹz",
            "how's" to "hˈaʊz",
            "who's" to "hˈuːz",
            "let's" to "lˈɛts",

            // Negative contractions
            "don't" to "dˈoʊnt",
            "doesn't" to "dˈʌzənt",
            "didn't" to "dˈɪdənt",
            "won't" to "wˈoʊnt",
            "wouldn't" to "wˈʊdənt",
            "can't" to "kˈænt",
            "couldn't" to "kˈʊdənt",
            "shouldn't" to "ʃˈʊdənt",
            "isn't" to "ˈɪzənt",
            "aren't" to "ˈɑːɹənt",
            "wasn't" to "wˈʌzənt",
            // Kokoro vocab lacks ɝ; use ɛɹ as a close substitute so the
            // tokenizer doesn't drop a syllable here.
            "weren't" to "wˈɛɹnt",
            "hasn't" to "hˈæzənt",
            "haven't" to "hˈævənt",
            "hadn't" to "hˈædənt",

            // Ubiquitous casual misses
            "ok" to "oʊkˈeɪ",
        )

        /**
         * Words shorter than this fall through to letter-by-letter
         * spelling instead of grapheme-to-phoneme. 1-3 letters are most
         * often acronyms / IDs / Roman numerals, where letter-spelling
         * is the right behavior.
         */
        private const val GRAPHEME_MIN_LEN = 4

        /**
         * Two-letter graphemes that pronounce as a single phoneme.
         * Tried before single-letter rules. Keep the values keyed by
         * lowercase pairs.
         */
        private val DIGRAPHS: Map<String, String> = mapOf(
            // Consonant clusters
            "ng" to "ŋ",     "sh" to "ʃ",
            "ch" to "tʃ",    "th" to "θ",
            "ph" to "f",     "wh" to "w",
            "ck" to "k",     "qu" to "kw",
            "kn" to "n",     "gn" to "n",
            "wr" to "ɹ",
            // Vowel pairs (English approximations)
            "ai" to "eɪ",    "ay" to "eɪ",
            "ee" to "iː",    "ea" to "iː",
            "ie" to "iː",    "ei" to "eɪ",
            "oo" to "uː",    "ou" to "aʊ",
            "ow" to "aʊ",    "oy" to "ɔɪ",
            "oi" to "ɔɪ",    "au" to "ɔː",
            "aw" to "ɔː",    "ar" to "ɑːɹ",
            "or" to "ɔːɹ",   "er" to "ɜː",
            "ir" to "ɜː",    "ur" to "ɜː",
        )

        /**
         * Single-letter phoneme defaults. Picks the most common English
         * sound for each letter — coarse but predictable. Kokoro vocab
         * uses script `ɡ` (U+0261) for the voiced velar plosive.
         */
        private val SINGLE_LETTERS: Map<Char, String> = mapOf(
            'a' to "æ",      'b' to "b",
            'c' to "k",      'd' to "d",
            'e' to "ɛ",      'f' to "f",
            'g' to "ɡ",      'h' to "h",
            'i' to "ɪ",      'j' to "dʒ",
            'k' to "k",      'l' to "l",
            'm' to "m",      'n' to "n",
            'o' to "ɑ",      'p' to "p",
            'q' to "k",      'r' to "ɹ",
            's' to "s",      't' to "t",
            'u' to "ʌ",      'v' to "v",
            'w' to "w",      'x' to "ks",
            'y' to "j",      'z' to "z",
        )

        /**
         * Per-letter IPA names — used to spell OOV tokens letter by
         * letter when the grapheme-to-phoneme heuristic doesn't apply
         * (short acronyms, model numbers). "Bob" never lands here
         * because graphemeToPhoneme handles 4+ letter words; but "BMW"
         * (after the acronym normalizer hands it through) does.
         */
        private val LETTER_IPA: Map<Char, String> = mapOf(
            'a' to "ˈeɪ",       'b' to "bˈiː",
            'c' to "sˈiː",      'd' to "dˈiː",
            'e' to "ˈiː",       'f' to "ˈɛf",
            'g' to "dʒˈiː",     'h' to "ˈeɪtʃ",
            'i' to "ˈaɪ",       'j' to "dʒˈeɪ",
            'k' to "kˈeɪ",      'l' to "ˈɛl",
            'm' to "ˈɛm",       'n' to "ˈɛn",
            'o' to "ˈoʊ",       'p' to "pˈiː",
            'q' to "kjˈuː",     'r' to "ˈɑːɹ",
            's' to "ˈɛs",       't' to "tˈiː",
            'u' to "jˈuː",      'v' to "vˈiː",
            'w' to "dˈʌbəljuː", 'x' to "ˈɛks",
            'y' to "wˈaɪ",      'z' to "zˈiː",
        )

        private fun stripPunctuation(token: String): Triple<String, String, String> {
            var start = 0
            var end = token.length
            while (start < end && token[start] in PUNCT_CHARS) start++
            while (end > start && token[end - 1] in PUNCT_CHARS) end--
            val leading = token.substring(0, start)
            val core = token.substring(start, end)
            val trailing = token.substring(end)
            return Triple(leading, core, trailing)
        }
    }
}
