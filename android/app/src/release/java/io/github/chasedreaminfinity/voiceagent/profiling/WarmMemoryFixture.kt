package io.github.chasedreaminfinity.voiceagent.profiling

import android.content.Context
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore

/**
 * Release-build no-op stub of the warm-memory fixture loader. The
 * real implementation lives in `app/src/debug/.../WarmMemoryFixture.kt`
 * and reads a JSON fixture under `app/src/debug/assets/profiling/`.
 *
 * Gradle merges the per-build-type source set with `main`, so this
 * file ships in release variants and the debug variant ships the
 * other one — no `BuildConfig.DEBUG` branching at the call site.
 */
object WarmMemoryFixture {
    /** No-op on release. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun loadIfRequested(context: Context, store: MemoryStore) {
        // intentionally empty — fixture loading is debug-only
    }
}
