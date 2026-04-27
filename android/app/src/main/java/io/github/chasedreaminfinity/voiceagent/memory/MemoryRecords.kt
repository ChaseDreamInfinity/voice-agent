package io.github.chasedreaminfinity.voiceagent.memory

import kotlinx.serialization.Serializable

/**
 * Categories for [SemanticFact]. Mirrors the reference Python implementation —
 * lets retrieval format facts grouped by category in the system instruction.
 */
@Serializable
enum class FactCategory {
    DEMOGRAPHICS,    // name, age, location, employer, job title
    PREFERENCES,     // foods, languages, hobbies, tools, communication style
    RELATIONSHIPS,   // family, friends, colleagues
    PROJECTS,        // current work, travel plans, ongoing efforts
    GOALS,           // aspirations, learning paths
    OTHER;

    fun displayName(): String = when (this) {
        DEMOGRAPHICS -> "Demographics"
        PREFERENCES -> "Preferences"
        RELATIONSHIPS -> "Relationships"
        PROJECTS -> "Projects"
        GOALS -> "Goals"
        OTHER -> "Other"
    }
}

/**
 * Tier 1 — durable knowledge about the user. Persisted in `facts.json`.
 *
 * Keys are app-defined (e.g. `name`, `employer`, `prefers_python`). [value] is
 * the latest known value; an upsert on the same key replaces it. [confidence]
 * lets the model nudge the value (1.0 = explicit, 0.5 = inferred); we surface
 * it to retrieval so future turns can favor higher-confidence facts.
 */
@Serializable
data class SemanticFact(
    val key: String,
    val value: String,
    val category: FactCategory = FactCategory.OTHER,
    val confidence: Double = 1.0,
    val sourceSession: String? = null,
    val createdAt: Long,   // epoch millis (UTC)
    val updatedAt: Long,
)

/**
 * Tier 2 — one record per chat session. Persisted in `episodes.json`.
 *
 * [summary] / [topics] / [tasksCompleted] are filled at session end by a
 * single Gemma summarization call. Empty until then.
 */
@Serializable
data class Episode(
    val sessionId: String,
    val startedAt: Long,
    val endedAt: Long? = null,
    val summary: String? = null,
    val topics: List<String> = emptyList(),
    val tasksCompleted: List<String> = emptyList(),
)

/**
 * Tier 3 — in-process only. Session-scoped notes (mood, intent for *this*
 * conversation). Cleared on every new session. Not persisted.
 */
data class WorkingNote(
    val key: String,
    val value: String,
)
