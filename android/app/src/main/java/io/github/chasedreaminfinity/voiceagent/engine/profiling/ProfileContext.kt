package io.github.chasedreaminfinity.voiceagent.engine.profiling

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope

/**
 * Process-wide mode metadata shared by every [Profiler] emit. Reads
 * happen on every measurement (hot path); writes happen rarely (mode
 * transitions, model swaps, voice-mode entry/exit). The volatile
 * [modeCsv] field is precomputed so the hot path does not walk the
 * underlying map per emit.
 *
 * Set by [VoiceAgentApp] at process start; mutated by [ChatViewModel]
 * on input/vision/model transitions.
 *
 * Threading: [setMode] is `synchronized` so the recompute-after-put
 * race (two concurrent setters interleaving puts and reads) cannot
 * publish a CSV that lags behind the underlying map. Reads are
 * lock-free volatile reads — analysis joins on `turn_id`, not the
 * mode CSV, so a stale read for one log entry during a transition
 * is harmless.
 */
object ProfileContext {

    private val modeMap = ConcurrentHashMap<String, String>()

    /** Stable key order so the rendered CSV is comparable across processes. */
    private val ORDER = listOf("input", "vision", "model", "mem", "enc")

    @Volatile
    var modeCsv: String = ""
        private set

    @Volatile
    var currentTurnId: String? = null

    /**
     * Application context, set once from [VoiceAgentApp.onCreate].
     * Used by [Profiler.memSnapshot] to reach `ActivityManager`.
     */
    @Volatile
    var appContext: Context? = null

    /**
     * App-scoped IO supervisor, set once from [VoiceAgentApp.onCreate].
     * Used by non-coroutine callers that want to dispatch a
     * [Profiler.memSnapshot] without wiring `viewModelScope` into
     * every layer.
     */
    @Volatile
    var appScope: CoroutineScope? = null

    @Synchronized
    fun setMode(key: String, value: String) {
        modeMap[key] = value
        modeCsv = ORDER.mapNotNull { k -> modeMap[k]?.let { "$k=$it" } }.joinToString(",")
    }

    /** Test/teardown helper — clears all metadata. Not used in production. */
    @Synchronized
    internal fun resetForTesting() {
        modeMap.clear()
        modeCsv = ""
        currentTurnId = null
    }
}
