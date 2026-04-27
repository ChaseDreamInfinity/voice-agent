package io.github.chasedreaminfinity.voiceagent.memory

import io.github.chasedreaminfinity.voiceagent.engine.LlmEngine
import kotlinx.coroutines.flow.collect

/**
 * One-shot conversation summarizer. Called at session end to populate the
 * Episode's `summary` field; the result is what shows up in future turns'
 * `[Recent conversations]` block.
 *
 * Tools are explicitly empty — we don't want the model to call rememberFact
 * during summarization (extraction already happened during the live turns).
 *
 * MVP scope: returns a single free-form summary string. The reference
 * implementation also extracts a topics list + tasks_completed list — those
 * fields stay empty here. Adding them would require a structured-output
 * tool; deferred.
 */
object EpisodeSummarizer {

    suspend fun summarizeAndPersist(
        llm: LlmEngine,
        memory: MemoryStore,
        sessionId: String,
        history: List<Pair<String, String>>,
    ) {
        if (history.isEmpty()) {
            memory.setSessionSummary(sessionId, summary = "(empty session)", topics = emptyList(), tasksCompleted = emptyList())
            return
        }
        val prompt = "Summarize the conversation above in 2-4 sentences from the third person, " +
            "starting with \"The user\". Cover what the user shared, asked about, and any tasks " +
            "completed. Respond with only the summary, no preamble or trailing commentary."
        val sb = StringBuilder()
        try {
            llm.generateStream(
                userInput = prompt,
                history = history,
                systemInstruction = SUMMARIZER_INSTRUCTION,
                tools = emptyList(),
            ).collect { sb.append(it) }
            val summary = sb.toString().trim().ifBlank { "(empty summary)" }
            memory.setSessionSummary(sessionId, summary, emptyList(), emptyList())
        } catch (e: Exception) {
            memory.setSessionSummary(sessionId, "(summarization failed: ${e.message})", emptyList(), emptyList())
        }
    }

    private const val SUMMARIZER_INSTRUCTION =
        "You are summarizing a past conversation for storage in long-term memory. " +
            "Be neutral and factual. Don't address the user directly."
}
