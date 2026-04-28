package io.github.chasedreaminfinity.voiceagent

import android.app.Application
import android.content.Context
import io.github.chasedreaminfinity.voiceagent.engine.AgentEngine
import io.github.chasedreaminfinity.voiceagent.engine.LlmEngine
import io.github.chasedreaminfinity.voiceagent.engine.Models
import io.github.chasedreaminfinity.voiceagent.engine.profiling.ProfileContext
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore
import io.github.chasedreaminfinity.voiceagent.profiling.WarmMemoryFixture
import io.github.chasedreaminfinity.voiceagent.tools.BuiltinTools
import io.github.chasedreaminfinity.voiceagent.tools.MemoryTools
import io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel
import io.github.chasedreaminfinity.voiceagent.voice.KokoroTtsEngine
import io.github.chasedreaminfinity.voiceagent.voice.RoutingTtsEngine
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

class VoiceAgentApp : Application() {

    lateinit var llm: LlmEngine
        private set
    lateinit var memory: MemoryStore
        private set
    lateinit var agent: AgentEngine
        private set

    /**
     * App-scoped TTS instance — both children loaded eagerly at app
     * start so the first voice-mode entry doesn't pay session-creation
     * + warm-up cost. ChatViewModel awaits [ttsInitJob] before using it.
     */
    lateinit var tts: RoutingTtsEngine
        private set
    lateinit var ttsInitJob: Deferred<Boolean>
        private set

    // App-scoped IO supervisor used for one-shot startup work (memory
    // embedding backfill). Survives configuration changes; never cancelled
    // explicitly because the process death implicitly cancels it.
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        // Restore the user's last-picked model BEFORE constructing the engine
        // so LlmEngine.initialize() reads the correct profile via Models.current.
        val savedFileName = getSharedPreferences(ChatViewModel.PREFS, Context.MODE_PRIVATE)
            .getString(ChatViewModel.PREF_ACTIVE_MODEL, null)
        Models.all.firstOrNull { it.fileName == savedFileName }?.let { Models.current = it }

        // Seed the profiler context. Mode metadata flows into every
        // PROFILE.* line; appContext + appScope are the bridge for
        // memSnapshot's hop to Dispatchers.Default and for
        // non-coroutine callers. See engine/profiling/Profiler.kt.
        ProfileContext.appContext = applicationContext
        ProfileContext.appScope = appScope
        ProfileContext.setMode("model", modelTag(Models.current))
        ProfileContext.setMode("input", "text")
        ProfileContext.setMode("vision", "off")

        // Pre-create the Kokoro asset dirs at app start (under the app's UID)
        // so a later `adb push` lands in app-traversable directories. Without
        // this, `adb push` to a non-existent path creates the dir as the
        // `shell` user, mirroring the gotcha documented on `OnnxEncoder`. The
        // engine itself is constructed lazily inside `RoutingTtsEngine` on
        // first voice-mode entry; this just races the dir creation ahead.
        File(getExternalFilesDir(null), "${KokoroTtsEngine.KOKORO_DIR}/${KokoroTtsEngine.VOICES_DIR}").mkdirs()

        llm = LlmEngine(this)
        memory = MemoryStore.create(this)
        agent = AgentEngine(
            llm = llm,
            toolSets = listOf(BuiltinTools(this), MemoryTools(memory)),
            memory = memory,
        )

        // Backfill embeddings for any rows that don't have them — covers
        // facts/episodes that came over from the JSON migration and any
        // rows written before the encoder model was pushed to the
        // device. Idempotent and bounded; runs on IO so it doesn't
        // block onCreate. No-op if the encoder isn't loaded yet.
        appScope.launch { memory.ensureEmbeddingsBackfilled() }

        // Debug-build-only: pre-populate the memory store from a JSON
        // fixture when `adb shell setprop debug.va.preload_memory true`
        // is set. The release-source-set stub of WarmMemoryFixture is
        // a no-op, so this call is free in production builds. Runs
        // BEFORE any user interaction so the warm-* profiling
        // scenarios start with a fully-populated store.
        appScope.launch { WarmMemoryFixture.loadIfRequested(this@VoiceAgentApp, memory) }

        // Preload TTS at app start so the first voice-mode entry doesn't
        // pay the ONNX-session-create + voice-tensor-decode + warm-up
        // cost (~0.5–1 s on Snapdragon for the Kokoro path). System TTS
        // also warms its TextToSpeech connection here. ChatViewModel
        // awaits the resulting Deferred before using the engine, so a
        // user who enters voice mode before init finishes still gets
        // the right answer — they just wait the same time they would
        // have anyway, only the wait happens earlier.
        tts = RoutingTtsEngine(this)
        ttsInitJob = appScope.async { tts.initialize() }

        // Anchor #1 of seven memory snapshot points (see Profiler KDoc).
        // Captures the resident set right after construction so later
        // anchors can be diffed against a quiescent baseline.
        appScope.launch { Profiler.memSnapshot("app.onCreate") }
    }

    companion object {
        /**
         * Map a [ModelProfile] to the short tag the profiler uses
         * (`e2b` / `e4b` / unknown). Derived from `fileName` so adding
         * a new profile to [Models.all] doesn't require teaching the
         * profiler about it — just pick a filename containing the
         * tag substring (case-insensitive).
         */
        fun modelTag(profile: io.github.chasedreaminfinity.voiceagent.engine.ModelProfile): String {
            val lower = profile.fileName.lowercase()
            return when {
                "e2b" in lower -> "e2b"
                "e4b" in lower -> "e4b"
                else -> "unknown"
            }
        }
    }
}
