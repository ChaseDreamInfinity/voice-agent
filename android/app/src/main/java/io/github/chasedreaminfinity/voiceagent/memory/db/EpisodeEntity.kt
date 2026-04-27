package io.github.chasedreaminfinity.voiceagent.memory.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import io.github.chasedreaminfinity.voiceagent.memory.Episode

/**
 * Tier 2 — one row per chat session. Mirrors the [Episode] domain DTO.
 *
 * `endedAt` indexed because `recentEpisodes(limit)` orders by it; `summary`
 * isn't indexed (rare to query by string equality). The `embedding`
 * column is reserved for the upcoming sentence encoder, populated when
 * `setSessionSummary` lands a real summary string.
 */
@Entity(
    tableName = "episodes",
    indices = [Index("endedAt")],
)
internal data class EpisodeEntity(
    @PrimaryKey val sessionId: String,
    val startedAt: Long,
    val endedAt: Long?,
    val summary: String?,
    val topics: List<String>,
    val tasksCompleted: List<String>,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val embedding: ByteArray?,
) {
    fun toDomain(): Episode = Episode(
        sessionId = sessionId,
        startedAt = startedAt,
        endedAt = endedAt,
        summary = summary,
        topics = topics,
        tasksCompleted = tasksCompleted,
    )

    companion object {
        fun fromDomain(ep: Episode, embedding: ByteArray? = null) = EpisodeEntity(
            sessionId = ep.sessionId,
            startedAt = ep.startedAt,
            endedAt = ep.endedAt,
            summary = ep.summary,
            topics = ep.topics,
            tasksCompleted = ep.tasksCompleted,
            embedding = embedding,
        )
    }
}
