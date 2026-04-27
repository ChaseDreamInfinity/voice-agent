package io.github.chasedreaminfinity.voiceagent.memory

import io.github.chasedreaminfinity.voiceagent.memory.db.EpisodeDao
import io.github.chasedreaminfinity.voiceagent.memory.db.EpisodeEntity
import io.github.chasedreaminfinity.voiceagent.memory.db.FactDao
import io.github.chasedreaminfinity.voiceagent.memory.db.FactEntity

/**
 * In-memory DAO fakes for JVM tests. Room's `inMemoryDatabaseBuilder`
 * requires an Android `Context`, which JVM unit tests don't have without
 * Robolectric. These fakes implement the same `@Dao` interfaces with
 * MutableList backing — same observable behaviour, no Android dep.
 *
 * Used by `MemoryStoreTest` and `MigrationFromJsonTest`; production wires
 * the real Room-generated DAOs.
 */
internal class FakeFactDao : FactDao {
    private val rows = mutableListOf<FactEntity>()

    override suspend fun upsert(fact: FactEntity) {
        rows.removeAll { it.key == fact.key }
        rows.add(fact)
    }

    override suspend fun deleteByKey(key: String): Int {
        val before = rows.size
        rows.removeAll { it.key == key }
        return before - rows.size
    }

    override suspend fun all(): List<FactEntity> =
        rows.toList().sortedBy { it.key }

    override suspend fun byKey(key: String): FactEntity? =
        rows.firstOrNull { it.key == key }

    override suspend fun setEmbedding(key: String, embedding: ByteArray?) {
        val idx = rows.indexOfFirst { it.key == key }
        if (idx >= 0) rows[idx] = rows[idx].copy(embedding = embedding)
    }

    override suspend fun deleteAll() {
        rows.clear()
    }
}

internal class FakeEpisodeDao : EpisodeDao {
    private val rows = mutableListOf<EpisodeEntity>()

    override suspend fun upsert(episode: EpisodeEntity) {
        rows.removeAll { it.sessionId == episode.sessionId }
        rows.add(episode)
    }

    override suspend fun byId(id: String): EpisodeEntity? =
        rows.firstOrNull { it.sessionId == id }

    override suspend fun all(): List<EpisodeEntity> =
        rows.toList().sortedBy { it.startedAt }

    override suspend fun recent(currentSessionId: String?, limit: Int): List<EpisodeEntity> =
        rows.asSequence()
            .filter { it.endedAt != null && it.summary != null && it.sessionId != currentSessionId }
            .sortedByDescending { it.endedAt }
            .take(limit)
            .toList()

    override suspend fun markEnded(id: String, endedAt: Long) {
        val idx = rows.indexOfFirst { it.sessionId == id }
        if (idx >= 0 && rows[idx].endedAt == null) {
            rows[idx] = rows[idx].copy(endedAt = endedAt)
        }
    }

    override suspend fun setSummary(
        id: String,
        summary: String,
        topicsJson: List<String>,
        tasksJson: List<String>,
        endedAt: Long,
    ) {
        val idx = rows.indexOfFirst { it.sessionId == id }
        if (idx >= 0) {
            rows[idx] = rows[idx].copy(
                summary = summary,
                topics = topicsJson,
                tasksCompleted = tasksJson,
                endedAt = rows[idx].endedAt ?: endedAt,
            )
        }
    }

    override suspend fun setEmbedding(id: String, embedding: ByteArray?) {
        val idx = rows.indexOfFirst { it.sessionId == id }
        if (idx >= 0) rows[idx] = rows[idx].copy(embedding = embedding)
    }

    override suspend fun deleteSummaryNullRows(): Int {
        val before = rows.size
        rows.removeAll { it.summary == null }
        return before - rows.size
    }

    override suspend fun deleteAll() {
        rows.clear()
    }
}
