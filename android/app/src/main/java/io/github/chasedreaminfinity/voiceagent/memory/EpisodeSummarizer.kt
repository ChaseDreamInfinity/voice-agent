package io.github.chasedreaminfinity.voiceagent.memory

import android.util.Log
import io.github.chasedreaminfinity.voiceagent.engine.HistoryTurn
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
        history: List<HistoryTurn>,
    ) {
        // Empty conversation — nothing to summarize. Don't write a sentinel
        // ("(empty session)") summary because it'd survive the
        // MemoryStore.startSession GC sweep that drops summary-null rows.
        // The row stays open with summary = null and gets pruned next launch.
        if (history.isEmpty()) return

        val prompt = "Summarize the conversation above in 2-4 sentences from the third person, " +
            "starting with \"The user\". Cover what the user shared, asked about, and any tasks " +
            "completed. Respond with only the summary, no preamble or trailing commentary."
        val sb = StringBuilder()
        val summary = try {
            llm.generateStream(
                userInput = prompt,
                history = history,
                systemInstruction = SUMMARIZER_INSTRUCTION,
                tools = emptyList(),
            ).collect { sb.append(it) }
            sb.toString().trim()
        } catch (e: Exception) {
            // Same logic as the empty-history case: don't persist a sentinel
            // string that'd masquerade as content. Log so a developer
            // inspecting logcat sees the failure; the row will be GC'd.
            Log.w(TAG, "summarize failed for session $sessionId", e)
            ""
        }
        // Blank model output (rare but seen on tiny replies) is also no-content.
        if (summary.isNotEmpty()) {
            memory.setSessionSummary(sessionId, summary, emptyList(), emptyList())
        }
    }

    private const val TAG = "EpisodeSummarizer"

    private const val SUMMARIZER_INSTRUCTION =
        "You are summarizing a past conversation for storage in long-term memory. " +
            "Be neutral and factual. Don't address the user directly."
}
