package io.github.chasedreaminfinity.voiceagent.engine.profiling

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.tracing.Trace
import io.github.chasedreaminfinity.voiceagent.BuildConfig
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Single API surface for latency / event / memory measurements.
 *
 * Output is a stream of structured `Log.d` lines under tag
 * [TAG] = `"PROFILE"`, parsed offline by `scripts/profiling/summarize.py`.
 * Three line shapes:
 *
 *   - `PROFILE.LATENCY phase=<phase> mode=<csv> turn=<id|-> ms=<n>`
 *   - `PROFILE.EVENT name=<name> mode=<csv> turn=<id|-> [<kv pairs>]`
 *   - `PROFILE.MEM label=<label> mode=<csv> turn=<id|-> pssKb=<n> ...`
 *
 * Cost discipline:
 *   - [latency] is `inline`, two `nanoTime` reads, one `Log.d`. Zero
 *     allocation on the hot path. Trace.beginSection / endSection
 *     run unconditionally so systrace works on release too.
 *   - [event] is one `Log.d`, gated on [BuildConfig.PROFILE_ENABLED].
 *   - [memSnapshot] runs on `Dispatchers.Default` (never on the LLM
 *     IO worker) and triggers only at the seven anchors in the plan.
 *     `Debug.getMemoryInfo` is ~5–15 ms warm.
 *
 * On release builds [BuildConfig.PROFILE_ENABLED] is false and the
 * Log emit paths are elided. The Trace sections stay so a CLI
 * `perfetto` / `simpleperf` capture (enabled by `<profileable>` in
 * the manifest) still sees them.
 */
object Profiler {

    private const val TAG = "PROFILE"

    /** Convenience for callers that capture their own start nanos. */
    fun nowNanos(): Long = SystemClock.elapsedRealtimeNanos()

    /**
     * Wrap [block] in a Trace section + nanos delta + structured Log
     * line. Inlined so the compiled call site is two nanos reads, a
     * Trace begin/end pair, and a `Log.d` invocation when profiling
     * is enabled.
     */
    inline fun <T> latency(phase: String, block: () -> T): T {
        Trace.beginSection("VA.$phase")
        val t0 = SystemClock.elapsedRealtimeNanos()
        try {
            return block()
        } finally {
            if (BuildConfig.PROFILE_ENABLED) {
                val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000
                Log.d(
                    "PROFILE",
                    "PROFILE.LATENCY phase=$phase mode=${ProfileContext.modeCsv} " +
                        "turn=${ProfileContext.currentTurnId ?: "-"} ms=$ms",
                )
            }
            Trace.endSection()
        }
    }

    /**
     * One-shot delta from a manually captured start time. Use when
     * the start point is in a different stack frame from the end
     * (e.g. `streamStartMs` in ChatViewModel).
     */
    fun mark(phase: String, t0Nanos: Long) {
        if (!BuildConfig.PROFILE_ENABLED) return
        val ms = (SystemClock.elapsedRealtimeNanos() - t0Nanos) / 1_000_000
        Log.d(
            TAG,
            "PROFILE.LATENCY phase=$phase mode=${ProfileContext.modeCsv} " +
                "turn=${ProfileContext.currentTurnId ?: "-"} ms=$ms",
        )
    }

    /**
     * Discrete signal with no duration (VAD onset, tool-call entry,
     * model-swap, etc.). Optional [kv] is appended verbatim — pass
     * `"ms=42 bytes=1024"` etc., space-delimited.
     */
    fun event(name: String, kv: String = "") {
        if (!BuildConfig.PROFILE_ENABLED) return
        val turn = ProfileContext.currentTurnId ?: "-"
        val suffix = if (kv.isEmpty()) "" else " $kv"
        Log.d(TAG, "PROFILE.EVENT name=$name mode=${ProfileContext.modeCsv} turn=$turn$suffix")
    }

    /**
     * Mint a fresh turn id and publish it to [ProfileContext]. Returns
     * the id so callers can stash it in a local for cross-thread
     * correlation if needed (the ChatViewModel turn lifecycle is
     * single-threaded; but the SDK tool-dispatch worker reads
     * `currentTurnId` at emit time).
     */
    fun startTurn(): String {
        val id = UUID.randomUUID().toString().substring(0, 8)
        ProfileContext.currentTurnId = id
        return id
    }

    fun endTurn() {
        ProfileContext.currentTurnId = null
    }

    /**
     * Capture process memory state and emit a `PROFILE.MEM` line.
     * Hops to `Dispatchers.Default` so the call doesn't take the
     * Dispatchers.IO LLM worker thread (Debug.getMemoryInfo is
     * synchronous and may stall briefly).
     *
     * Suspend so callers can `await` at coroutine entry/exit; non-
     * coroutine callers should dispatch via
     * `ProfileContext.appScope?.launch { Profiler.memSnapshot(...) }`.
     */
    suspend fun memSnapshot(label: String) {
        if (!BuildConfig.PROFILE_ENABLED) return
        val ctx = ProfileContext.appContext ?: return
        withContext(Dispatchers.Default) {
            val pid = Process.myPid()
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val info = am.getProcessMemoryInfo(intArrayOf(pid)).firstOrNull() ?: return@withContext
            val pssKb = info.totalPss
            val privateDirtyKb = info.totalPrivateDirty
            val javaHeapKb = info.getMemoryStat("summary.java-heap")?.toIntOrNull() ?: -1
            val nativeHeapKb = info.getMemoryStat("summary.native-heap")?.toIntOrNull() ?: -1
            val availMb = mi.availMem / (1024 * 1024)
            val totalMb = mi.totalMem / (1024 * 1024)
            val uptimeMs = SystemClock.uptimeMillis()
            Log.d(
                TAG,
                "PROFILE.MEM label=$label mode=${ProfileContext.modeCsv} " +
                    "turn=${ProfileContext.currentTurnId ?: "-"} " +
                    "pssKb=$pssKb privateDirtyKb=$privateDirtyKb " +
                    "javaHeapKb=$javaHeapKb nativeHeapKb=$nativeHeapKb " +
                    "availMb=$availMb totalMb=$totalMb uptimeMs=$uptimeMs",
            )
        }
    }
}
