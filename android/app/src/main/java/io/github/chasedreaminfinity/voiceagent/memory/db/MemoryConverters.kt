package io.github.chasedreaminfinity.voiceagent.memory.db

import androidx.room.TypeConverter
import io.github.chasedreaminfinity.voiceagent.memory.FactCategory
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Type converters for Room. Two non-primitive columns need help:
 *
 * - `FactCategory` is stored as the enum's name (TEXT). On deserialize we
 *   tolerate unknown names by falling back to `OTHER` so a future enum
 *   addition (or a manual edit gone wrong) never crashes startup.
 * - `List<String>` (used for `topics` and `tasksCompleted` on episodes) is
 *   stored as a JSON-encoded TEXT. The empty-list case round-trips as `[]`.
 */
internal class MemoryConverters {

    @TypeConverter
    fun categoryToString(category: FactCategory): String = category.name

    @TypeConverter
    fun stringToCategory(name: String): FactCategory =
        runCatching { FactCategory.valueOf(name) }.getOrDefault(FactCategory.OTHER)

    @TypeConverter
    fun stringListToString(list: List<String>): String =
        JSON.encodeToString(STRING_LIST_SERIALIZER, list)

    @TypeConverter
    fun stringToStringList(s: String): List<String> = runCatching {
        JSON.decodeFromString(STRING_LIST_SERIALIZER, s)
    }.getOrDefault(emptyList())

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val STRING_LIST_SERIALIZER = ListSerializer(String.serializer())
    }
}
