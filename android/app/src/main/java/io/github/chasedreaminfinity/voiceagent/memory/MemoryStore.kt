package io.github.chasedreaminfinity.voiceagent.memory

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Three-tier memory orchestrator. Adapted from a Python `agent-starter`
 * reference (semantic facts / episodes / working notes), with two
 * intentional adaptations for an on-device Gemma host:
 *
 * 1. **Extraction is tool-based, not post-turn-LLM-extraction.** Facts /
 *    notes are written via the [io.github.chasedreaminfinity.voiceagent.tools.MemoryTools]
 *    `@Tool` methods that the model invokes during normal turns. The
 *    reference runs a second LLM pass after every turn — that doubles
 *    Gemma 4's per-turn inference cost.
 * 2. **No neural embeddings in v1.** Episode retrieval is pure recency.
 *    Adding ONNX-based semantic search later is a clean follow-up (the ONNX
 *    runtime is already on classpath via `android-vad`).
 */
class MemoryStore internal constructor(rootDir: File) {

    /** Production constructor — stores under `<filesDir>/memory`. */
    constructor(context: Context) : this(File(context.filesDir, "memory"))

    private val store = JsonStore(rootDir)
    private val mutex = Mutex()

    private var facts: MutableList<SemanticFact> = store.loadList<SemanticFact>("facts").toMutableList()
    private var episodes: MutableList<Episode> = store.loadList<Episode>("episodes").toMutableList()
    private val working: MutableMap<String, String> = mutableMapOf()

    private var currentSessionId: String? = null

    // ---- Session lifecycle -------------------------------------------------

    /**
     * Start a new session. Clears working memory (intentional — it's
     * session-scoped) and inserts an [Episode] row with an open `endedAt`.
     *
     * **Garbage-collect summary-less rows**: any pre-existing episode
     * with `summary == null` carries no retrieval value (the
     * [recentEpisodes] filter already excludes them) and so contributes
     * nothing but disk noise. Drop them on session start. This catches
     * two failure modes in one sweep:
     *  1. Pure orphans (`endedAt == null` too) left behind by app
     *     crashes, swipe-away from recents, or OS low-memory kills.
     *  2. Cleanly-ended sessions whose summarization task was
     *     interrupted (e.g., the IO coroutine launched from
     *     `clearMessages` didn't finish before app exit).
     */
    suspend fun startSession(): String = mutex.withLock {
        working.clear()
        episodes.removeAll { it.summary == null }
        val id = UUID.randomUUID().toString()
        episodes.add(Episode(sessionId = id, startedAt = System.currentTimeMillis()))
        store.saveList("episodes", episodes)
        currentSessionId = id
        id
    }

    /**
     * Mark the current session ended. Call this on chat clear or ViewModel
     * teardown. Caller is expected to follow with [setSessionSummary] once
     * the summarization LLM call completes.
     */
    suspend fun endSession() = mutex.withLock {
        val id = currentSessionId ?: return@withLock
        val idx = episodes.indexOfLast { it.sessionId == id }
        if (idx >= 0 && episodes[idx].endedAt == null) {
            episodes[idx] = episodes[idx].copy(endedAt = System.currentTimeMillis())
            store.saveList("episodes", episodes)
        }
        currentSessionId = null
    }

    suspend fun setSessionSummary(
        sessionId: String,
        summary: String,
        topics: List<String>,
        tasksCompleted: List<String>,
    ) = mutex.withLock {
        val idx = episodes.indexOfLast { it.sessionId == sessionId }
        if (idx >= 0) {
            episodes[idx] = episodes[idx].copy(
                summary = summary,
                topics = topics,
                tasksCompleted = tasksCompleted,
                endedAt = episodes[idx].endedAt ?: System.currentTimeMillis(),
            )
            store.saveList("episodes", episodes)
        }
    }

    fun currentSession(): String? = currentSessionId

    // ---- Tier 1 — semantic facts -------------------------------------------

    suspend fun upsertFact(
        key: String,
        value: String,
        category: FactCategory = FactCategory.OTHER,
        confidence: Double = 1.0,
    ) = mutex.withLock {
        val now = System.currentTimeMillis()
        val existing = facts.indexOfFirst { it.key == key }
        if (existing >= 0) {
            facts[existing] = facts[existing].copy(
                value = value,
                category = category,
                confidence = confidence,
                sourceSession = currentSessionId,
                updatedAt = now,
            )
        } else {
            facts.add(
                SemanticFact(
                    key = key, value = value, category = category, confidence = confidence,
                    sourceSession = currentSessionId, createdAt = now, updatedAt = now,
                )
            )
        }
        store.saveList("facts", facts)
    }

    suspend fun forgetFact(key: String): Boolean = mutex.withLock {
        val removed = facts.removeAll { it.key == key }
        if (removed) store.saveList("facts", facts)
        removed
    }

    fun allFacts(): List<SemanticFact> = facts.toList()

    // ---- Tier 2 — episodes -------------------------------------------------

    /** Recent completed episodes by recency (most recent first). */
    fun recentEpisodes(limit: Int = 3): List<Episode> = episodes
        .filter { it.endedAt != null && it.summary != null && it.sessionId != currentSessionId }
        .sortedByDescending { it.endedAt }
        .take(limit)

    fun allEpisodes(): List<Episode> = episodes.toList()

    // ---- Tier 3 — working notes --------------------------------------------

    fun noteWorking(key: String, value: String) {
        working[key] = value
    }

    fun workingNotes(): List<WorkingNote> =
        working.entries.map { (k, v) -> WorkingNote(k, v) }

    // ---- Prompt assembly ---------------------------------------------------

    /**
     * Format the three tiers into a context block to prepend to the agent's
     * system instruction. Returns null when nothing is known yet so the
     * caller can pass the bare base instruction.
     */
    fun buildContext(): String? {
        val factsByCategory = facts.groupBy { it.category }
        val episodes = recentEpisodes()
        val notes = workingNotes()
        if (factsByCategory.isEmpty() && episodes.isEmpty() && notes.isEmpty()) return null

        val sb = StringBuilder()
        sb.append("\n[What you know about the user]")

        // Facts grouped by category, stable order.
        FactCategory.values().forEach { cat ->
            val rows = factsByCategory[cat]?.sortedBy { it.key } ?: return@forEach
            sb.append("\n  ").append(cat.displayName())
            rows.forEach { sb.append("\n    ").append(it.key).append(": ").append(it.value) }
        }

        if (episodes.isNotEmpty()) {
            sb.append("\n\n[Recent conversations]")
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            episodes.forEach { ep ->
                val d = ep.endedAt?.let { date.format(Date(it)) } ?: "?"
                sb.append("\n  ").append(d).append(": ").append(ep.summary ?: "(no summary)")
            }
        }

        if (notes.isNotEmpty()) {
            sb.append("\n\n[Current session notes]")
            notes.forEach { sb.append("\n  ").append(it.key).append(": ").append(it.value) }
        }

        sb.append("\n[End of memory]")
        return sb.toString()
    }
}
