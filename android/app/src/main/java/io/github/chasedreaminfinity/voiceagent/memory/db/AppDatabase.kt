package io.github.chasedreaminfinity.voiceagent.memory.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

/**
 * Single Room database for the durable memory tiers. The third tier
 * (working notes) stays in-process — no row to persist.
 *
 * `exportSchema = true` writes a baseline schema JSON to `app/schemas/`
 * so future migrations have something to diff against. The JSON is
 * checked in; bumping `version` from 1 will require either an
 * `AutoMigration` or an explicit `Migration` object.
 */
@Database(
    entities = [FactEntity::class, EpisodeEntity::class],
    version = 1,
    exportSchema = true,
)
@TypeConverters(MemoryConverters::class)
internal abstract class AppDatabase : RoomDatabase() {

    abstract fun factDao(): FactDao
    abstract fun episodeDao(): EpisodeDao

    companion object {
        private const val DB_NAME = "memory.db"

        /** Production builder — `<context.filesDir>/../databases/memory.db`. */
        fun create(context: Context): AppDatabase = Room
            .databaseBuilder(context.applicationContext, AppDatabase::class.java, DB_NAME)
            .build()
    }
}
