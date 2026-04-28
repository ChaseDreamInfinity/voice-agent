package io.github.chasedreaminfinity.voiceagent.tools

import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import com.google.ai.edge.litertlm.ToolSet
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler
import io.github.chasedreaminfinity.voiceagent.memory.FactCategory
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore
import kotlinx.coroutines.runBlocking

/**
 * Tool surface for memory writes. The reference Python implementation runs a
 * second LLM extraction pass after every turn; that doubles inference cost on
 * a small on-device model. Instead, we let the model record memories *during*
 * the turn via these tools — the LiteRT-LM SDK already dispatches tool calls
 * natively, so extraction costs nothing extra.
 *
 * The [MemoryStore] suspend functions are bridged via [runBlocking] because
 * the SDK invokes tool methods synchronously on a worker thread. The mutex
 * inside [MemoryStore] keeps tier writes safe even if the SDK ever calls
 * tools concurrently.
 */
class MemoryTools(private val store: MemoryStore) : ToolSet {

    @Tool(description = "Save a durable fact about the user that should persist across future conversations — name, employer, location, preferences, family, ongoing projects, goals. Use a stable snake_case key; an existing key is overwritten. Only call this for genuinely useful, durable information the user has stated or strongly implied.")
    fun rememberFact(
        @ToolParam(description = "Stable snake_case identifier for the fact, e.g. 'name', 'employer', 'favorite_food', 'spouse', 'current_project'. Use the same key to update a previously stored fact.")
        key: String,
        @ToolParam(description = "The fact's value, e.g. 'Alice', 'Globex', 'Thai curry'.")
        value: String,
        @ToolParam(description = "One of: demographics, preferences, relationships, projects, goals, other.")
        category: String = "other",
    ): Map<String, String> = Profiler.latency("tool.rememberFact") {
        runBlocking {
            if (key.isBlank() || value.isBlank()) return@runBlocking mapOf("error" to "key and value must be non-empty")
            store.upsertFact(
                key = key.trim().lowercase(),
                value = value.trim(),
                category = parseCategory(category),
            )
            mapOf("status" to "remembered $key=$value")
        }
    }

    @Tool(description = "Remove a previously remembered fact about the user — call this when the user asks to forget something or when a fact is no longer true.")
    fun forgetFact(
        @ToolParam(description = "The snake_case key of the fact to remove, e.g. 'employer'.")
        key: String,
    ): Map<String, String> = Profiler.latency("tool.forgetFact") {
        runBlocking {
            val removed = store.forgetFact(key.trim().lowercase())
            if (removed) mapOf("status" to "forgot $key") else mapOf("status" to "no fact named $key")
        }
    }

    @Tool(description = "Save a session-only note about the user's current state — mood, immediate intent, transient context. Cleared when the conversation ends. Use for things like 'seems stressed', 'is booking a flight right now', 'wants very short answers'.")
    fun noteThis(
        @ToolParam(description = "Short snake_case label for the note, e.g. 'mood', 'intent', 'tone_preference'.")
        key: String,
        @ToolParam(description = "The note's value, e.g. 'in a hurry', 'booking a flight', 'wants brief answers'.")
        value: String,
    ): Map<String, String> = Profiler.latency("tool.noteThis") {
        if (key.isBlank() || value.isBlank()) return@latency mapOf("error" to "key and value must be non-empty")
        store.noteWorking(key.trim().lowercase(), value.trim())
        mapOf("status" to "noted $key=$value")
    }

    @Tool(description = "Look up what you've remembered about the user. Use when the user asks about prior facts ('do you remember my employer?', 'what did I tell you about my kids?') or when you need a specific detail not visible in the system context. Returns the top matching facts by semantic similarity.")
    fun recallFact(
        @ToolParam(description = "Free-text query describing what to look up, e.g. 'employer', 'children's names', 'travel plans', 'dietary restrictions'.")
        query: String,
    ): Map<String, Any> = Profiler.latency("tool.recallFact") {
        runBlocking {
            val q = query.trim()
            if (q.isBlank()) return@runBlocking mapOf<String, Any>("error" to "query must be non-empty")
            val hits = store.recallFacts(q, k = 3)
            if (hits.isEmpty()) {
                mapOf("status" to "no matching facts (semantic retrieval may be disabled if the encoder isn't loaded)")
            } else {
                mapOf("facts" to hits.map { f ->
                    mapOf(
                        "key" to f.key,
                        "value" to f.value,
                        "category" to f.category.name.lowercase(),
                        "confidence" to f.confidence,
                    )
                })
            }
        }
    }

    private fun parseCategory(s: String): FactCategory = try {
        FactCategory.valueOf(s.trim().uppercase())
    } catch (_: IllegalArgumentException) {
        FactCategory.OTHER
    }
}
