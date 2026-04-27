package io.github.chasedreaminfinity.voiceagent.voice

/**
 * Splits a streaming text buffer into chunks for low-latency TTS queueing.
 * Used by ChatViewModel to drain finished sentences (and, optionally,
 * clauses) out of the model's token stream.
 *
 * Lives at the package level (not on either TTS engine) because both
 * [SystemTtsEngine] and [KokoroTtsEngine] consume the same chunks, and
 * the routing layer doesn't care which one's static helper runs.
 *
 * **Clause-level chunking** is on by default with [MIN_CLAUSE_WORDS] = 6.
 * It exists to reduce time-to-first-audio: Kokoro is a non-streaming
 * vocoder, so the *first* audio plays only after the first chunk's full
 * inference completes. Flushing at clause boundaries when enough words
 * have accumulated lets Kokoro start inferring earlier and on a shorter
 * input — both shrinking the perceived latency vs system TTS. Sentence
 * terminators always flush; ASCII clause marks (`,;:`) flush only past
 * the word-count threshold; CJK clause marks (`，；：`) and em/en-dash
 * always flush (semantically unambiguous; CJK output routes to system
 * TTS anyway, so fragment risk is low).
 */
object SentenceExtractor {

    /**
     * Default minimum word count before an ASCII clause boundary flushes.
     * Tuned empirically: 6 keeps tiny fragments like "Yes, sure," from
     * splitting while still firing on long opening clauses like
     * "I think we should consider doing this carefully,".
     */
    const val MIN_CLAUSE_WORDS = 6

    // ASCII sentence terminators require trailing whitespace or end-of-string
    // so we don't split mid-decimal ("3.14"). CJK terminators (。！？) are
    // unambiguous on their own and don't take trailing whitespace.
    private const val SENTENCE_END_PATTERN = """(?:[.!?](?:\s|$))|[。！？]"""

    // ASCII clause boundaries need the same trailing-whitespace gate as the
    // sentence terminators — without it, "1,234" and "3:30" false-flush.
    private const val ASCII_CLAUSE_PATTERN = """[,;:](?:\s|$)"""

    // CJK clause marks are unambiguous and rare-enough to flush always.
    private const val CJK_CLAUSE_PATTERN = """[，；：]"""

    // Em-dash + en-dash — strong semantic boundary, never appears inside tokens.
    private const val DASH_PATTERN = """[—–]"""

    private val COMBINED = Regex(
        "(?<sentTerm>$SENTENCE_END_PATTERN)|" +
            "(?<cjkClause>$CJK_CLAUSE_PATTERN)|" +
            "(?<dash>$DASH_PATTERN)|" +
            "(?<asciiClause>$ASCII_CLAUSE_PATTERN)",
    )

    /**
     * Drain finished chunks from [buffer] into a list. Sentence
     * terminators always flush; ASCII clause boundaries flush only when
     * ≥ [minClauseWords] words have accumulated since the last flush.
     * The buffer is mutated in place — emitted text is removed; any
     * unflushed remainder stays for the next call.
     */
    fun extractSentences(
        buffer: StringBuilder,
        minClauseWords: Int = MIN_CLAUSE_WORDS,
    ): List<String> {
        val sentences = mutableListOf<String>()
        while (true) {
            val match = findNextFlushable(buffer, minClauseWords) ?: break
            val end = match.range.last + 1
            sentences.add(buffer.substring(0, end).trim())
            buffer.delete(0, end)
        }
        return sentences
    }

    /**
     * Walk forward from the start of the buffer; return the first match
     * that satisfies the flush rules. A non-flushing clause boundary is
     * skipped past (no advance of the emit cursor) so a later sentence
     * terminator can still pick up the whole accumulated chunk.
     */
    private fun findNextFlushable(buffer: StringBuilder, minClauseWords: Int): MatchResult? {
        var pos = 0
        while (pos <= buffer.length) {
            val match = COMBINED.find(buffer, pos) ?: return null
            if (shouldFlush(match, buffer, minClauseWords)) return match
            pos = match.range.last + 1
        }
        return null
    }

    private fun shouldFlush(
        match: MatchResult,
        buffer: StringBuilder,
        minClauseWords: Int,
    ): Boolean = when {
        match.groups["sentTerm"] != null -> true
        match.groups["cjkClause"] != null -> true
        match.groups["dash"] != null -> true
        match.groups["asciiClause"] != null ->
            countWords(buffer, 0, match.range.first) >= minClauseWords
        else -> false
    }

    /**
     * Count whitespace-delimited words between [start] and [endExclusive]
     * in [buffer]. Used by the clause-boundary gate to decide whether
     * the chunk-so-far is long enough to flush.
     */
    private fun countWords(buffer: CharSequence, start: Int, endExclusive: Int): Int {
        var count = 0
        var inWord = false
        for (i in start until endExclusive) {
            if (buffer[i].isWhitespace()) {
                if (inWord) {
                    count++
                    inWord = false
                }
            } else {
                inWord = true
            }
        }
        if (inWord) count++
        return count
    }
}
