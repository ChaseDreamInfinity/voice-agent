package io.github.chasedreaminfinity.voiceagent.memory

import android.content.Context
import android.util.Log
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler
import io.github.chasedreaminfinity.voiceagent.memory.db.AppDatabase
import io.github.chasedreaminfinity.voiceagent.memory.db.EpisodeDao
import io.github.chasedreaminfinity.voiceagent.memory.db.EpisodeEntity
import io.github.chasedreaminfinity.voiceagent.memory.db.FactDao
import io.github.chasedreaminfinity.voiceagent.memory.db.FactEntity
import io.github.chasedreaminfinity.voiceagent.memory.embeddings.EmbeddingIndex
import io.github.chasedreaminfinity.voiceagent.memory.embeddings.Encoder
import io.github.chasedreaminfinity.voiceagent.memory.embeddings.OnnxEncoder
import io.github.chasedreaminfinity.voiceagent.memory.embeddings.toBlob
import io.github.chasedreaminfinity.voiceagent.memory.embeddings.toFloatArray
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
    private val encoder: Encoder? = null,
    migrationRoot: File? = null,
) {

    companion object {
        /**
         * Production factory. Owns the Room database lifecycle (single
         * instance per app process), wires the [OnnxEncoder] for
         * semantic retrieval (lazy-loads from
         * `<filesDir>/embeddings/`), and points the one-shot JSON
         * migration at `<filesDir>/memory/` so existing
         * `facts.json` / `episodes.json` from the previous build are
         * absorbed on first launch with the new build.
         */
        fun create(context: Context): MemoryStore {
            val db = AppDatabase.create(context)
            return MemoryStore(
                factDao = db.factDao(),
                episodeDao = db.episodeDao(),
                encoder = OnnxEncoder(context),
                migrationRoot = File(context.filesDir, "memory"),
            )
        }

        private const val TAG = "MemoryStore"

        /** Default top-k for [recallFacts] when the caller doesn't override. */
        const val DEFAULT_FACT_TOP_K = 3
    }

    private val mutex = Mutex()

    // In-memory mirror of the persisted tiers. Hydrated once at init from
    // Room (and from the legacy JSON files via the one-shot migration).
    // Kept in sync with the DAOs on every write so the existing sync
    // accessors (allFacts, allEpisodes, recentEpisodes, buildContext) stay
    // sync.
    private var facts: MutableList<SemanticFact> = mutableListOf()
    private var episodes: MutableList<Episode> = mutableListOf()
    private val working: MutableMap<String, String> = mutableMapOf()

    // Cosine indexes over fact / episode embeddings. Hydrated at init
    // from the BLOB columns; kept in sync on every write that produced
    // a non-null embedding. Empty when the encoder isn't loaded yet
    // (model files missing) — semantic retrieval silently degrades to
    // dump-all in that case.
    private val factIndex = EmbeddingIndex()
    private val episodeIndex = EmbeddingIndex()

    private var currentSessionId: String? = null

    init {
        // runBlocking in init mirrors the prior JsonStore behaviour (sync
        // file IO at construction). The cost is bounded: a few DAO reads
        // (~ms each) plus a possible one-time JSON ingestion the first
        // time the new build runs against an old install.
        //
        // We do NOT trigger encoder load here — first encode (typically
        // from a background backfill or an upsertFact) does that lazily
        // on Dispatchers.IO so the constructor stays cheap.
        runBlocking {
            Profiler.latency("mem.store.init") {
                migrateFromJsonIfPresent(migrationRoot)
                facts = factDao.all().map { it.toDomain() }.toMutableList()
                episodes = episodeDao.all().map { it.toDomain() }.toMutableList()
                // Hydrate indexes from the BLOB columns. Rows that were never
                // embedded (legacy JSON migrants, or rows written before the
                // encoder was loaded) just don't appear in the index.
                for (row in factDao.all()) {
                    row.embedding?.let { factIndex.put(row.key, it.toFloatArray()) }
                }
                for (row in episodeDao.all()) {
                    row.embedding?.let { episodeIndex.put(row.sessionId, it.toFloatArray()) }
                }
            }
        }
    }

    /**
     * Encode any rows with null embeddings — covers JSON-migrated rows
     * and rows written before the encoder was available. Idempotent;
     * call from a background coroutine after [VoiceAgentApp] has
     * finished its hot-path setup. No-op when the encoder isn't loaded.
     *
     * Encoding runs OUTSIDE the mutex (each `enc.encode` is tens to
     * hundreds of ms of ONNX inference). Holding the mutex across the
     * loop would block any concurrent `upsertFact` / `forgetFact` /
     * `startSession` for the entire backfill. We instead snapshot the
     * unembedded rows under the lock, encode them lock-free, then
     * write back under a fresh lock.
     */
    suspend fun ensureEmbeddingsBackfilled() {
        Profiler.latency("mem.backfill") {
            val enc = encoder ?: return@latency

            // Snapshot work under the lock — short critical section.
            data class FactWork(val key: String, val text: String)
            data class EpisodeWork(val sessionId: String, val text: String)
            val factWork: List<FactWork>
            val episodeWork: List<EpisodeWork>
            mutex.withLock {
                factWork = factDao.all()
                    .filter { it.embedding == null }
                    .map { FactWork(it.key, "${it.key}: ${it.value}") }
                episodeWork = episodeDao.all()
                    .filter { it.embedding == null && it.summary != null }
                    .map { EpisodeWork(it.sessionId, it.summary!!) }
            }

            // Encode lock-free; per-row event so we can see the long
            // tail of the backfill in the profiling log.
            val factVecs = factWork.mapNotNull { w ->
                val t0 = Profiler.nowNanos()
                val vec = enc.encode(w.text)
                Profiler.event("mem.backfill.encode", "ms=${(Profiler.nowNanos() - t0) / 1_000_000} kind=fact")
                vec?.let { w.key to it }
            }
            val episodeVecs = episodeWork.mapNotNull { w ->
                val t0 = Profiler.nowNanos()
                val vec = enc.encode(w.text)
                Profiler.event("mem.backfill.encode", "ms=${(Profiler.nowNanos() - t0) / 1_000_000} kind=episode")
                vec?.let { w.sessionId to it }
            }

            // Write back under the lock.
            if (factVecs.isEmpty() && episodeVecs.isEmpty()) return@latency
            mutex.withLock {
                for ((key, vec) in factVecs) {
                    factDao.setEmbedding(key, vec.toBlob())
                    factIndex.put(key, vec)
                }
                for ((id, vec) in episodeVecs) {
                    episodeDao.setEmbedding(id, vec.toBlob())
                    episodeIndex.put(id, vec)
                }
            }
            Log.i(TAG, "backfilled ${factVecs.size + episodeVecs.size} embeddings")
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
    ) {
        // Encode the summary outside the mutex (same reasoning as upsertFact).
        val embed = Profiler.latency("mem.encode.write") { encoder?.encode(summary) }
        mutex.withLock {
            val now = System.currentTimeMillis()
            episodeDao.setSummary(sessionId, summary, topics, tasksCompleted, now)
            if (embed != null) episodeDao.setEmbedding(sessionId, embed.toBlob())
            val idx = episodes.indexOfLast { it.sessionId == sessionId }
            if (idx >= 0) {
                episodes[idx] = episodes[idx].copy(
                    summary = summary,
                    topics = topics,
                    tasksCompleted = tasksCompleted,
                    endedAt = episodes[idx].endedAt ?: now,
                )
            }
            if (embed != null) episodeIndex.put(sessionId, embed)
        }
    }

    fun currentSession(): String? = currentSessionId

    // ---- Tier 1 — semantic facts -------------------------------------------

    suspend fun upsertFact(
        key: String,
        value: String,
        category: FactCategory = FactCategory.OTHER,
        confidence: Double = 1.0,
    ) {
        // Encode OUTSIDE the mutex — the encoder runs on Dispatchers.IO
        // and shouldn't block other writes for hundreds of ms while it
        // tokenizes + runs the ONNX session. The mutex protects only
        // the DAO+mirror+index write.
        val embeddingBytes = Profiler.latency("mem.encode.write") {
            encoder?.encode("$key: $value")?.let { vec ->
                VecPair(vec, vec.toBlob())
            }
        }
        mutex.withLock {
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
            factDao.upsert(FactEntity.fromDomain(next, embedding = embeddingBytes?.bytes))
            if (existing >= 0) facts[existing] = next else facts.add(next)
            if (embeddingBytes != null) factIndex.put(key, embeddingBytes.vec)
        }
    }

    suspend fun forgetFact(key: String): Boolean = mutex.withLock {
        val rows = factDao.deleteByKey(key)
        val mirrorRemoved = facts.removeAll { it.key == key }
        factIndex.remove(key)
        rows > 0 || mirrorRemoved
    }

    fun allFacts(): List<SemanticFact> = facts.toList()

    /**
     * Top-[k] facts most similar to [query] by cosine in the embedding
     * space. Returns an empty list when the index is empty (encoder
     * not loaded, or no embedded rows yet) — callers should treat that
     * as "fall back to recency" or "skip the recall." Encoding the
     * query happens outside the mutex; the index lookup + mirror
     * read are inside it (the EmbeddingIndex contract calls itself
     * not-thread-safe; the mutex is the discipline).
     */
    suspend fun recallFacts(query: String, k: Int = DEFAULT_FACT_TOP_K): List<SemanticFact> {
        return Profiler.latency("mem.recallFacts") {
            val q = encoder?.encode(query) ?: return@latency emptyList()
            mutex.withLock {
                val hits = factIndex.topK(q, k)
                if (hits.isEmpty()) emptyList()
                else {
                    val byKey = facts.associateBy { it.key }
                    hits.mapNotNull { (id, _) -> byKey[id] }
                }
            }
        }
    }

    /** Box for the encoded vector + its serialized BLOB form. */
    private data class VecPair(val vec: FloatArray, val bytes: ByteArray) {
        // data class would synthesise structural equals on the arrays
        // (reference identity), which we don't need; this class is
        // private and never compared. Suppress the lint anyway.
    }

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
     *
     * When [query] is non-null and the encoder is loaded, facts and
     * episodes are filtered to the top-k most cosine-similar to the
     * query — keeps the prompt focused as memory grows. When [query] is
     * null (or the encoder isn't loaded yet), falls back to the legacy
     * dump-all-with-recent-episodes behaviour. In both modes the
     * rendered block is hard-capped at [MAX_CONTEXT_CHARS] so a
     * fact-rich user can't push the prompt past Gemma's KV budget.
     *
     * Each fact line is suffixed with `(age, confidence-glyph)` so the
     * model can reason about freshness — `name: Alice (today, ◆◆◆)`.
     */
    suspend fun buildContext(query: String? = null): String? = Profiler.latency("mem.buildContext") {
        val notes = workingNotes()
        val (factsToRender, episodesToRender) = pickRetrieval(query)
        if (factsToRender.isEmpty() && episodesToRender.isEmpty() && notes.isEmpty()) return@latency null

        val sb = StringBuilder()
        if (factsToRender.isNotEmpty()) {
            sb.append("\n[What you know about the user]")
            // Group by category, stable enum order. Within category,
            // confidence DESC then updatedAt DESC so the highest-trust,
            // freshest facts surface first.
            val grouped = factsToRender.groupBy { it.category }
            FactCategory.values().forEach { cat ->
                val rows = grouped[cat] ?: return@forEach
                if (rows.isEmpty()) return@forEach
                sb.append("\n  ").append(cat.displayName())
                rows.sortedWith(
                    compareByDescending<SemanticFact> { it.confidence }
                        .thenByDescending { it.updatedAt },
                ).forEach { f ->
                    sb.append("\n    ").append(f.key).append(": ").append(f.value)
                        .append(" (").append(formatAge(f.updatedAt))
                        .append(", ").append(formatConfidence(f.confidence)).append(")")
                }
            }
        }

        if (episodesToRender.isNotEmpty()) {
            sb.append("\n\n[Recent conversations]")
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            episodesToRender.forEach { ep ->
                val d = ep.endedAt?.let { date.format(Date(it)) } ?: "?"
                sb.append("\n  ").append(d).append(": ").append(ep.summary ?: "(no summary)")
            }
        }

        if (notes.isNotEmpty()) {
            sb.append("\n\n[Current session notes]")
            notes.forEach { sb.append("\n  ").append(it.key).append(": ").append(it.value) }
        }

        sb.append("\n[End of memory]")
        val rendered = sb.toString()
        if (rendered.length <= MAX_CONTEXT_CHARS) rendered
        else rendered.take(MAX_CONTEXT_CHARS) + "\n[memory truncated]"
    }

    /**
     * Choose the facts and episodes to render in [buildContext]. Top-k
     * by query embedding when the encoder is loaded and the indexes are
     * non-empty; recency-only fallback otherwise (and identical legacy
     * behaviour when [query] is null).
     *
     * Logs the cosine hits at DEBUG so a contributor can verify
     * retrieval per turn via `adb logcat -s MemoryStore`.
     */
    private suspend fun pickRetrieval(query: String?): Pair<List<SemanticFact>, List<Episode>> = Profiler.latency("mem.pickRetrieval") {
        if (query.isNullOrBlank() || encoder == null || factIndex.isEmpty()) {
            return@latency facts.toList() to recentEpisodes()
        }
        val qVec = encoder.encode(query)
            ?: return@latency facts.toList() to recentEpisodes()

        // Index lookup + mirror reads under the mutex — see EmbeddingIndex
        // KDoc for the contract.
        val factHits: List<Pair<String, Float>>
        val episodeHits: List<Pair<String, Float>>
        val pickedFacts: List<SemanticFact>
        val pickedEpisodes: List<Episode>
        mutex.withLock {
            factHits = factIndex.topK(qVec, K_FACTS)
            episodeHits = episodeIndex.topK(qVec, K_EPISODES)
            val byKey = facts.associateBy { it.key }
            val byId = episodes.associateBy { it.sessionId }
            pickedFacts = factHits.mapNotNull { (id, _) -> byKey[id] }
            pickedEpisodes = episodeHits
                .mapNotNull { (id, _) -> byId[id] }
                .filter { it.endedAt != null && it.summary != null && it.sessionId != currentSessionId }
        }

        // Debug trace for verifying cosine ranking per turn. Gated on
        // BuildConfig.DEBUG isn't worth the dependency from memory/ →
        // app/, but Log.d itself is a no-op in release builds (the JNI
        // log call short-circuits on the priority threshold). String
        // formatting still happens; keep it cheap.
        if (factHits.isNotEmpty() || episodeHits.isNotEmpty()) {
            Log.d(
                TAG,
                "retrieval q='${query.take(60)}' → facts=${factHits.joinToString(",") { "${it.first}=%.2f".format(it.second) }} " +
                    "episodes=${episodeHits.joinToString(",") { "${it.first.take(8)}=%.2f".format(it.second) }}",
            )
        }
        pickedFacts to pickedEpisodes
    }

    private fun formatAge(updatedAt: Long): String {
        val now = System.currentTimeMillis()
        val days = ((now - updatedAt) / 86_400_000L).toInt()
        return when {
            days < 1 -> "today"
            days == 1 -> "1 day ago"
            days < 30 -> "$days days ago"
            days < 365 -> "${days / 30} mo ago"
            else -> "${days / 365} yr ago"
        }
    }

    private fun formatConfidence(c: Double): String = when {
        c >= 0.9 -> "◆◆◆"
        c >= 0.6 -> "◆◆"
        else -> "◆"
    }
}

/** Top-k for fact retrieval in [MemoryStore.buildContext] when a query is supplied. */
private const val K_FACTS = 8
/** Top-k for episode retrieval in [MemoryStore.buildContext] when a query is supplied. */
private const val K_EPISODES = 3
/** Hard cap on rendered memory-context length so a fact-rich user can't blow Gemma's KV budget. */
private const val MAX_CONTEXT_CHARS = 2400
