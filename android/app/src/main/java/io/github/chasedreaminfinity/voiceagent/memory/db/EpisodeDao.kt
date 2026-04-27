package io.github.chasedreaminfinity.voiceagent.memory.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * DAO for episode rows. The orphan-GC sweep that used to live in
 * `MemoryStore.startSession` (drop summary-null rows) becomes a single
 * `DELETE` query here.
 */
@Dao
internal interface EpisodeDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(episode: EpisodeEntity)

    @Query("SELECT * FROM episodes WHERE sessionId = :id")
    suspend fun byId(id: String): EpisodeEntity?

    @Query("SELECT * FROM episodes ORDER BY startedAt ASC")
    suspend fun all(): List<EpisodeEntity>

    /** Recent completed-and-summarized episodes, most recent first. */
    @Query(
        """
        SELECT * FROM episodes
        WHERE endedAt IS NOT NULL
          AND summary IS NOT NULL
          AND sessionId != :currentSessionId
        ORDER BY endedAt DESC
        LIMIT :limit
        """,
    )
    suspend fun recent(currentSessionId: String?, limit: Int): List<EpisodeEntity>

    @Query("UPDATE episodes SET endedAt = :endedAt WHERE sessionId = :id AND endedAt IS NULL")
    suspend fun markEnded(id: String, endedAt: Long)

    @Query(
        """
        UPDATE episodes
           SET summary = :summary,
               topics = :topicsJson,
               tasksCompleted = :tasksJson,
               endedAt = COALESCE(endedAt, :endedAt)
         WHERE sessionId = :id
        """,
    )
    suspend fun setSummary(
        id: String,
        summary: String,
        topicsJson: List<String>,
        tasksJson: List<String>,
        endedAt: Long,
    )

    @Query("UPDATE episodes SET embedding = :embedding WHERE sessionId = :id")
    suspend fun setEmbedding(id: String, embedding: ByteArray?)

    /**
     * Drop every row whose `summary` is still null. Called from
     * `MemoryStore.startSession` to GC orphans from app crashes,
     * swipe-aways, or interrupted summarization tasks. The retrieval
     * filter already excludes these rows, so dropping them changes
     * nothing user-facing — just keeps the table tidy.
     */
    @Query("DELETE FROM episodes WHERE summary IS NULL")
    suspend fun deleteSummaryNullRows(): Int

    @Query("DELETE FROM episodes")
    suspend fun deleteAll()
}
