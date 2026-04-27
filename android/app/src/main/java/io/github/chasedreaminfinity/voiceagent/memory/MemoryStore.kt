package io.github.chasedreaminfinity.voiceagent.memory

import android.content.Context
import android.util.Log
import io.github.chasedreaminfinity.voiceagent.memory.db.AppDatabase
import io.github.chasedreaminfinity.voiceagent.memory.db.EpisodeDao
import io.github.chasedreaminfinity.voiceagent.memory.db.EpisodeEntity
import io.github.chasedreaminfinity.voiceagent.memory.db.FactDao
import io.github.chasedreaminfinity.voiceagent.memory.db.FactEntity
import kotlinx.coroutines.runBlocking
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
 *    runtime is already on classpath via `android-vad`). Entity rows
 *    already carry a nullable `embedding` BLOB column for that round.
 *
 * Storage is now Room (SQLite) — replaces the earlier per-tier JSON-file
 * design. Production rows live in `<filesDir>/../databases/memory.db`.
 * Tier 3 (working notes) stays in-process — no row to persist.
 */
class MemoryStore internal constructor(
    private val factDao: FactDao,
    private val episodeDao: EpisodeDao,
    migrationRoot: File? = null,
) {

    companion object {
        /**
         * Production factory. Owns the Room database lifecycle (single
         * instance per app process) and points the one-shot JSON
         * migration at `<context.filesDir>/memory/` so existing
         * `facts.json` / `episodes.json` from the previous build are
         * absorbed on first launch with the new build.
         */
        fun create(context: Context): MemoryStore {
            val db = AppDatabase.create(context)
            return MemoryStore(
                factDao = db.factDao(),
                episodeDao = db.episodeDao(),
                migrationRoot = File(context.filesDir, "memory"),
            )
        }

        private const val TAG = "MemoryStore"
    }

    private val mutex = Mutex()

    // In-memory mirror of the persisted tiers. Hydrated once at init from
    // Room (and from the legacy JSON files via the one-shot migration).
    // Kept in sync with the DAOs on every write so the existing sync
    // accessors (allFacts, allEpisodes, recentEpisodes, buildContext) stay
    // sync — semantic-retrieval refactor will switch these to suspend
    // DAO queries and drop the mirror.
    private var facts: MutableList<SemanticFact> = mutableListOf()
    private var episodes: MutableList<Episode> = mutableListOf()
    private val working: MutableMap<String, String> = mutableMapOf()

    private var currentSessionId: String? = null

    init {
        // runBlocking in init mirrors the prior JsonStore behaviour (sync
        // file IO at construction). The cost is bounded: a few DAO reads
        // (~ms each) plus a possible one-time JSON ingestion the first
        // time the new build runs against an old install.
        runBlocking {
            migrateFromJsonIfPresent(migrationRoot)
            facts = factDao.all().map { it.toDomain() }.toMutableList()
            episodes = episodeDao.all().map { it.toDomain() }.toMutableList()
        }
    }

    /**
     * One-shot legacy-JSON → Room ingestion. Runs on every `MemoryStore`
     * construction but no-ops when the JSON files are already gone (the
     * common case after first migration). Idempotent: skips if Room
     * already has rows for that tier, so a stale `.json` left in place
     * doesn't double-insert.
     */
    private suspend fun migrateFromJsonIfPresent(root: File?) {
        if (root == null) return
        val factsFile = File(root, "facts.json")
        val episodesFile = File(root, "episodes.json")
        if (!factsFile.exists() && !episodesFile.exists()) return

        val jsonStore = JsonStore(root)
        val jsonFacts = if (factsFile.exists()) jsonStore.loadList<SemanticFact>("facts") else emptyList()
        val jsonEpisodes = if (episodesFile.exists()) jsonStore.loadList<Episode>("episodes") else emptyList()

        if (jsonFacts.isNotEmpty() && factDao.all().isEmpty()) {
            jsonFacts.forEach { factDao.upsert(FactEntity.fromDomain(it)) }
        }
        if (jsonEpisodes.isNotEmpty() && episodeDao.all().isEmpty()) {
            jsonEpisodes.forEach { episodeDao.upsert(EpisodeEntity.fromDomain(it)) }
        }

        // Rename the JSON files so they're not re-read on the next
        // launch, but keep them around (don't delete) for forensic
        // recovery if the migration was wrong. App data clear wipes
        // the .migrated.* files alongside everything else.
        val ts = System.currentTimeMillis()
        if (factsFile.exists()) factsFile.renameTo(File(root, "facts.json.migrated.$ts"))
        if (episodesFile.exists()) episodesFile.renameTo(File(root, "episodes.json.migrated.$ts"))
        Log.i(TAG, "migrated ${jsonFacts.size} facts, ${jsonEpisodes.size} episodes from JSON to Room")
    }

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
        episodeDao.deleteSummaryNullRows()
        episodes.removeAll { it.summary == null }

        val id = UUID.randomUUID().toString()
        val ep = Episode(sessionId = id, startedAt = System.currentTimeMillis())
        episodeDao.upsert(EpisodeEntity.fromDomain(ep))
        episodes.add(ep)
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
        val now = System.currentTimeMillis()
        episodeDao.markEnded(id, now)
        val idx = episodes.indexOfLast { it.sessionId == id }
        if (idx >= 0 && episodes[idx].endedAt == null) {
            episodes[idx] = episodes[idx].copy(endedAt = now)
        }
        currentSessionId = null
    }

    suspend fun setSessionSummary(
        sessionId: String,
        summary: String,
        topics: List<String>,
        tasksCompleted: List<String>,
    ) = mutex.withLock {
        val now = System.currentTimeMillis()
        episodeDao.setSummary(sessionId, summary, topics, tasksCompleted, now)
        val idx = episodes.indexOfLast { it.sessionId == sessionId }
        if (idx >= 0) {
            episodes[idx] = episodes[idx].copy(
                summary = summary,
                topics = topics,
                tasksCompleted = tasksCompleted,
                endedAt = episodes[idx].endedAt ?: now,
            )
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
        val next = if (existing >= 0) {
            facts[existing].copy(
                value = value,
                category = category,
                confidence = confidence,
                sourceSession = currentSessionId,
                updatedAt = now,
            )
        } else {
            SemanticFact(
                key = key, value = value, category = category, confidence = confidence,
                sourceSession = currentSessionId, createdAt = now, updatedAt = now,
            )
        }
        factDao.upsert(FactEntity.fromDomain(next))
        if (existing >= 0) facts[existing] = next else facts.add(next)
    }

    suspend fun forgetFact(key: String): Boolean = mutex.withLock {
        val rows = factDao.deleteByKey(key)
        val mirrorRemoved = facts.removeAll { it.key == key }
        rows > 0 || mirrorRemoved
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
