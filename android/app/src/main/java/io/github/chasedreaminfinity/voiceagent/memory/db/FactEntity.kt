package io.github.chasedreaminfinity.voiceagent.memory.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import io.github.chasedreaminfinity.voiceagent.memory.FactCategory
import io.github.chasedreaminfinity.voiceagent.memory.SemanticFact

/**
 * Tier 1 — durable knowledge about the user. Mirrors the [SemanticFact]
 * domain DTO; the entity exists so Room can manage persistence while the
 * DTO stays free of `@Entity`/`@PrimaryKey` annotations and remains the
 * type the rest of the app sees.
 *
 * Indexes cover the two read patterns that aren't on the primary key:
 *  - `category` for the `buildContext` grouping (one scan per tier render).
 *  - `updatedAt` for future "recent facts" queries (e.g., debug UI / freshness ordering).
 *
 * The `embedding` column is reserved for the upcoming on-device sentence
 * encoder. Stays nullable so existing rows migrate without re-encoding;
 * callers populate it lazily on first read after the encoder lands.
 */
@Entity(
    tableName = "facts",
    indices = [
        Index("category"),
        Index("updatedAt"),
    ],
)
internal data class FactEntity(
    @PrimaryKey val key: String,
    val value: String,
    val category: FactCategory,
    val confidence: Double,
    @ColumnInfo(name = "sourceSession") val sourceSession: String?,
    val createdAt: Long,
    val updatedAt: Long,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val embedding: ByteArray?,
) {
    fun toDomain(): SemanticFact = SemanticFact(
        key = key,
        value = value,
        category = category,
        confidence = confidence,
        sourceSession = sourceSession,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    companion object {
        fun fromDomain(fact: SemanticFact, embedding: ByteArray? = null) = FactEntity(
            key = fact.key,
            value = fact.value,
            category = fact.category,
            confidence = fact.confidence,
            sourceSession = fact.sourceSession,
            createdAt = fact.createdAt,
            updatedAt = fact.updatedAt,
            embedding = embedding,
        )
    }
}
