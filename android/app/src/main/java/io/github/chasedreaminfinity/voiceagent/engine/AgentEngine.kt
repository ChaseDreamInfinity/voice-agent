package io.github.chasedreaminfinity.voiceagent.engine

import com.google.ai.edge.litertlm.ToolSet
import com.google.ai.edge.litertlm.tool
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Thin orchestrator over [LlmEngine]. Owns the assistant's base system
 * instruction and the registered tool sets; delegates streaming + native tool
 * dispatch to the LiteRT-LM SDK via `ConversationConfig.tools` and
 * `automaticToolCalling`.
 *
 * Tools are declared as `@Tool`-annotated methods on classes implementing
 * [ToolSet] (see `tools/BuiltinTools.kt` and `tools/MemoryTools.kt`). The SDK
 * detects tool calls in the model's output, invokes the matching method, and
 * feeds the result back as `Content.ToolResponse` for continuation — no
 * app-side text scanning.
 *
 * If a [MemoryStore] is supplied, every [run] call rebuilds the system
 * instruction with the latest persisted facts + recent episode summaries +
 * working notes prepended. Memory context is composed just-in-time per turn
 * so writes inside one turn are visible to the next.
 */
class AgentEngine(
    private val llm: LlmEngine,
    toolSets: List<ToolSet>,
    private val memory: MemoryStore? = null,
) {

    /** Convenience overload for callers (e.g. tests) with a single tool set. */
    constructor(
        llm: LlmEngine,
        toolSet: ToolSet,
        memory: MemoryStore? = null,
    ) : this(llm, listOf(toolSet), memory)

    private val toolProviders = toolSets.map { tool(it) }

    fun run(
        userInput: String,
        history: List<HistoryTurn> = emptyList(),
    ): Flow<String> = flow {
        // Build the system instruction inside the flow builder so the
        // suspend `memory.buildContext(query)` is in scope. Pass the
        // user's text as the query so semantic-retrieval surfaces the
        // facts most relevant to *this* turn.
        val sysInstr = Profiler.latency("agent.composeSystemInstruction") {
            composeSystemInstruction(query = userInput)
        }
        Profiler.latency("agent.run.text") {
            llm.generateStream(
                userInput = userInput,
                history = capHistoryImages(history),
                systemInstruction = sysInstr,
                tools = toolProviders,
            ).collect { emit(it) }
        }
    }

    /**
     * Audio-input variant. **Two-pass design**:
     * 1. **Transcribe pass** — `transcribe(audio)` runs the audio through
     *    Gemma with no tools and a transcribe-only system instruction. The
     *    streamed text *is* the verbatim transcript; we collect it and
     *    invoke [onTranscript] before starting pass 2. This is deterministic:
     *    the model has no escape hatch (no tools to call instead) and no
     *    prior-turn history to bias the language detection.
     * 2. **Reply pass** — `run(transcript, history)` runs as a normal text
     *    turn with full `toolProviders` and conversation history. Reply
     *    language follows the [BASE_INSTRUCTION] "match the user's most
     *    recent message" rule, which Gemma follows much more reliably on
     *    text input than on raw audio.
     *
     * An earlier single-pass design — audio in, with a transcription tool the
     * model was instructed to call first — was unreliable: when the model
     * dropped the tool call, it also tended to drop the language-matching
     * rule and reply in the prior turn's language. Two-pass eliminates both
     * failure modes by removing the audio→reply path entirely.
     *
     * Cost: one extra LM prefill per turn (audio→transcript, then text→reply
     * instead of audio→reply). The audio encoder pass is the slow part and
     * still runs only once. Net latency overhead is small (~+0.5–1 s).
     */
    fun run(
        audioBytes: ByteArray,
        history: List<HistoryTurn> = emptyList(),
        onTranscript: (String) -> Unit,
    ): Flow<String> = run(audioBytes, imageJpeg = null, history = history, onTranscript = onTranscript)

    /**
     * Audio + optional vision variant. Same two-pass design as the audio-only
     * overload, but pass 2 swaps in [LlmEngine.generateStream]'s image+text
     * overload when [imageJpeg] is non-null.
     *
     * Pass 1 (transcribe) deliberately omits the image: the transcript should
     * be a faithful record of what the user *said*, independent of what's in
     * the frame. Including the image here would risk Gemma describing the
     * image instead of transcribing speech, and would slow the transcribe
     * pass by a vision-encoder prefill we don't need.
     */
    fun run(
        audioBytes: ByteArray,
        imageJpeg: ByteArray?,
        history: List<HistoryTurn> = emptyList(),
        onTranscript: (String) -> Unit,
    ): Flow<String> = flow {
        val sb = StringBuilder()
        Profiler.latency("agent.pass1.collect") {
            transcribe(audioBytes).collect { sb.append(it) }
        }
        val transcript = sb.toString().trim().ifEmpty { "[unintelligible audio]" }
        onTranscript(transcript)
        val tag = if (imageJpeg != null) "agent.pass2.replyImage" else "agent.pass2.reply"
        Profiler.latency(tag) {
            val replyFlow = if (imageJpeg != null) {
                val sysInstr = Profiler.latency("agent.composeSystemInstruction") {
                    composeSystemInstruction(query = transcript)
                }
                llm.generateStream(
                    userInput = transcript,
                    imageJpeg = imageJpeg,
                    history = capHistoryImages(history),
                    systemInstruction = sysInstr,
                    tools = toolProviders,
                )
            } else run(transcript, history)
            replyFlow.collect { emit(it) }
        }
    }

    /**
     * Transcription-only pass: feeds the audio into Gemma with a strict
     * system instruction to emit only the verbatim transcript as plain text,
     * and no tools registered (so the model can't dodge into a tool call).
     * No history, no memory context — keeps the output focused on what was
     * actually said and prevents prior turns from biasing the language.
     */
    fun transcribe(audioBytes: ByteArray): Flow<String> = flow {
        Profiler.latency("agent.pass1.transcribe") {
            llm.generateStream(
                audioBytes = audioBytes,
                history = emptyList(),
                systemInstruction = TRANSCRIBE_INSTRUCTION,
                tools = emptyList(),
            ).collect { emit(it) }
        }
    }

    /**
     * Compose the per-turn system instruction. [query] is the user's
     * current message text; passing it through to `memory.buildContext`
     * lets semantic retrieval surface the topically-relevant facts /
     * episodes for *this* turn rather than dumping everything.
     */
    private suspend fun composeSystemInstruction(query: String? = null): String {
        val context = memory?.buildContext(query)
        val guidance = if (memory != null) MEMORY_GUIDANCE else null
        return listOfNotNull(BASE_INSTRUCTION, guidance, context).joinToString("\n")
    }

    companion object {
        /**
         * How many prior-turn images survive in history when fed to the LLM.
         * Currently 0: the SDK appears to enforce an EXACT match between
         * `EngineConfig.maxNumImages` and the count of `Content.ImageBytes`
         * in each prompt, so we can't vary image count per turn while the
         * cap is engine-global. Setting this to 0 strips history images
         * upstream of the LLM and keeps every turn at "exactly 0 or 1
         * image" depending on whether the camera was on. Bumping this
         * requires resolving the SDK's exact-count behaviour first.
         */
        internal const val MAX_PRIOR_IMAGES = 0

        /**
         * Strip older history images so the LLM call respects the
         * `EngineConfig.maxNumImages` budget. Works on a defensive copy —
         * never mutates the caller's list. Public so AgentEngineTest can
         * exercise the cap directly without spinning up a real LlmEngine.
         */
        internal fun capHistoryImages(
            history: List<HistoryTurn>,
            maxPriorImages: Int = MAX_PRIOR_IMAGES,
        ): List<HistoryTurn> {
            if (maxPriorImages <= 0) return history.map { it.copy(image = null) }
            var remaining = maxPriorImages
            return history.asReversed().map { turn ->
                when {
                    turn.image == null -> turn
                    remaining > 0 -> { remaining--; turn }
                    else -> turn.copy(image = null)
                }
            }.asReversed()
        }

        private const val BASE_INSTRUCTION =
            "You are a helpful voice assistant. Keep responses concise — they will be spoken aloud. " +
                "Reply in the same language as the user's most recent message."

        private const val MEMORY_GUIDANCE =
            "\nYou have memory tools. Call rememberFact when the user shares a durable fact " +
                "about themselves (name, employer, location, preferences, family, ongoing projects, " +
                "goals). Call noteThis for session-only context (mood, current intent). Call " +
                "forgetFact when a fact is no longer true or the user asks you to forget. Don't " +
                "narrate that you remembered something — just call the tool and continue."

        private const val TRANSCRIBE_INSTRUCTION =
            "Transcribe the user's spoken audio verbatim. Output ONLY the transcription, " +
                "as a single line of plain text in the language the user actually spoke. Do " +
                "NOT add any prefix like 'The user said:' or 'Transcript:', do not summarize, " +
                "do not translate, do not answer the user's question, do not add commentary " +
                "or punctuation that wasn't spoken. Just the words."
    }
}
