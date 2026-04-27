package io.github.chasedreaminfinity.voiceagent.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import java.io.File

/**
 * Atomic JSON file persistence for memory tiers. One file per record type
 * (e.g. `facts.json`, `episodes.json`). Designed for small data (hundreds of
 * facts, dozens of episodes) — every save is a full rewrite. If the corpus
 * grows past that scale, swap to Room without touching callers.
 *
 * Atomicity: writes go to `<name>.json.tmp` and are renamed over the target,
 * so a crash mid-write leaves the previous file intact. Reads return an
 * empty list on missing/corrupt input rather than throwing — the worst case
 * is a fresh-start memory state, never a startup crash.
 */
internal class JsonStore(val rootDir: File) {

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    inline fun <reified T> loadList(name: String): List<T> {
        val file = File(rootDir, "$name.json")
        if (!file.exists() || file.length() == 0L) return emptyList()
        return try {
            JSON.decodeFromString(serializer(), file.readText())
        } catch (_: Exception) {
            emptyList()
        }
    }

    inline fun <reified T> saveList(name: String, items: List<T>) {
        val file = File(rootDir, "$name.json")
        val tmp = File(rootDir, "$name.json.tmp")
        tmp.writeText(JSON.encodeToString(serializer<List<T>>(), items))
        // rename is atomic on the same filesystem (always true for app-private dirs).
        if (!tmp.renameTo(file)) {
            // Fallback: copy + delete. Should never happen on Android internal storage.
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    companion object {
        val JSON = Json {
            ignoreUnknownKeys = true   // forward-compat for added fields
            prettyPrint = true         // helps when inspecting via `adb pull`
            encodeDefaults = true
        }
    }
}
