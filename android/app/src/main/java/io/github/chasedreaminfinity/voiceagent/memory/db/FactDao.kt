package io.github.chasedreaminfinity.voiceagent.memory.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * DAO for the durable-facts tier. All reads/writes are suspending; the
 * mutex that the old `MemoryStore` used for tier-write atomicity is no
 * longer needed because Room's per-row updates are atomic on their own.
 */
@Dao
internal interface FactDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(fact: FactEntity)

    @Query("DELETE FROM facts WHERE `key` = :key")
    suspend fun deleteByKey(key: String): Int   // returns rowcount; >0 = removed

    @Query("SELECT * FROM facts ORDER BY `key` ASC")
    suspend fun all(): List<FactEntity>

    @Query("SELECT * FROM facts WHERE `key` = :key")
    suspend fun byKey(key: String): FactEntity?

    @Query("UPDATE facts SET embedding = :embedding WHERE `key` = :key")
    suspend fun setEmbedding(key: String, embedding: ByteArray?)

    @Query("DELETE FROM facts")
    suspend fun deleteAll()
}
