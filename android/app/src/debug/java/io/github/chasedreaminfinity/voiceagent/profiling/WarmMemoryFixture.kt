package io.github.chasedreaminfinity.voiceagent.profiling

import android.content.Context
import android.util.Log
import io.github.chasedreaminfinity.voiceagent.engine.profiling.ProfileContext
import io.github.chasedreaminfinity.voiceagent.memory.FactCategory
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore
import org.json.JSONObject

/**
 * Debug-build-only memory fixture loader. Pre-populates the
 * [MemoryStore] with 50 facts + 5 episode summaries from
 * `app/src/debug/assets/profiling/warm_memory.json` so the
 * `warm-*` profiling scenarios can exercise the
 * `mem.buildContext` / `mem.recallFacts` / `encoder.encode`
 * paths against a non-empty store without hand-typing fixture
 * data on each cold boot.
 *
 * Gated by the `debug.va.preload_memory` system property — set
 * via `adb shell setprop debug.va.preload_memory true` before
 * launching the app. The matching no-op stub at
 * `app/src/release/.../profiling/WarmMemoryFixture.kt` keeps
 * the function callable from `VoiceAgentApp.onCreate` regardless
 * of build type.
 *
 * Idempotency: only loads when the store is empty (no facts, no
 * episodes). Re-launching with the property still set against an
 * already-warm store is a no-op, so the fixture won't compound
 * across runs. To reset, call `clearMessages` (sweeps null-summary
 * episodes) or wipe app data.
 */
object WarmMemoryFixture {

    private const val TAG = "WarmMemoryFixture"
    private const val SYSPROP = "debug.va.preload_memory"
    private const val ASSET_PATH = "profiling/warm_memory.json"

    /**
     * Read the system property and, if true, populate [store] from
     * the asset. Idempotent. Suspending because [MemoryStore]'s
     * upserts are suspend; called from `appScope.launch { ... }` in
     * VoiceAgentApp so the cold-start hot path isn't blocked.
     */
    suspend fun loadIfRequested(context: Context, store: MemoryStore) {
        if (!isPropertyTrue()) return
        if (store.allFacts().isNotEmpty() || store.allEpisodes().isNotEmpty()) {
            Log.i(TAG, "fixture skipped — store already non-empty")
            ProfileContext.setMode("mem", "warm")
            return
        }
        try {
            val json = context.assets.open(ASSET_PATH).bufferedReader().use { it.readText() }
            val obj = JSONObject(json)
            val factsArr = obj.optJSONArray("facts") ?: return
            val episodesArr = obj.optJSONArray("episodes") ?: return

            for (i in 0 until factsArr.length()) {
                val f = factsArr.getJSONObject(i)
                val category = runCatching { FactCategory.valueOf(f.getString("category")) }
                    .getOrDefault(FactCategory.OTHER)
                store.upsertFact(
                    key = f.getString("key"),
                    value = f.getString("value"),
                    category = category,
                    confidence = f.optDouble("confidence", 1.0),
                )
            }

            for (i in 0 until episodesArr.length()) {
                val e = episodesArr.getJSONObject(i)
                val sessionId = store.startSession()
                store.endSession()
                val topics = e.optJSONArray("topics")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                } ?: emptyList()
                store.setSessionSummary(
                    sessionId = sessionId,
                    summary = e.getString("summary"),
                    topics = topics,
                    tasksCompleted = emptyList(),
                )
            }

            ProfileContext.setMode("mem", "warm")
            ProfileContext.setMode("enc", "present")
            Log.i(
                TAG,
                "fixture loaded: ${factsArr.length()} facts, ${episodesArr.length()} episodes",
            )
        } catch (e: Throwable) {
            Log.w(TAG, "fixture load failed", e)
        }
    }

    /**
     * Read the `debug.va.preload_memory` system property by shelling
     * out to `getprop`. Avoids the hidden-API reflection on
     * `android.os.SystemProperties` — `getprop` is a public binary
     * present on every Android device and works without elevated
     * permissions.
     */
    private fun isPropertyTrue(): Boolean {
        return try {
            val proc = ProcessBuilder("getprop", SYSPROP)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            proc.waitFor()
            output.equals("true", ignoreCase = true) || output == "1"
        } catch (e: Throwable) {
            Log.w(TAG, "getprop $SYSPROP failed: ${e.message}")
            false
        }
    }
}
