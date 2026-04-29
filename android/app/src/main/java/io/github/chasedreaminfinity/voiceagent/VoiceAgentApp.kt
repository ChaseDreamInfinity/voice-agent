package io.github.chasedreaminfinity.voiceagent

import android.app.Application
import android.content.Context
import io.github.chasedreaminfinity.voiceagent.engine.AgentEngine
import io.github.chasedreaminfinity.voiceagent.engine.LlmEngine
import io.github.chasedreaminfinity.voiceagent.engine.Models
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore
import io.github.chasedreaminfinity.voiceagent.tools.BuiltinTools
import io.github.chasedreaminfinity.voiceagent.tools.MemoryTools
import io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel
import io.github.chasedreaminfinity.voiceagent.voice.KokoroTtsEngine
import io.github.chasedreaminfinity.voiceagent.voice.RoutingTtsEngine
import io.github.chasedreaminfinity.voiceagent.voice.SmartTurnClassifier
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

    /**
     * On-device turn-completion classifier (Pipecat smart-turn-v3 ONNX).
     * Eagerly initialized at app start so the warm-up cost is paid
     * before the first SPEAKING phase. ChatViewModel calls
     * [SmartTurnClassifier.classifyTurnCompletion] directly; the
     * classifier itself fail-opens (returns null) until init finishes,
     * so we don't expose a Deferred for callers to await — the worst
     * case is a single early Final dropping as a backchannel before
     * the model is hot, well covered by the 2 s sustained-voicing
     * fast-path that doesn't depend on the classifier.
     */
    lateinit var smartTurn: SmartTurnClassifier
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

        // Pre-create the Kokoro asset dirs at app start (under the app's UID)
        // so a later `adb push` lands in app-traversable directories. Without
        // this, `adb push` to a non-existent path creates the dir as the
        // `shell` user, mirroring the gotcha documented on `OnnxEncoder`. The
        // engine itself is constructed lazily inside `RoutingTtsEngine` on
        // first voice-mode entry; this just races the dir creation ahead.
        File(getExternalFilesDir(null), "${KokoroTtsEngine.KOKORO_DIR}/${KokoroTtsEngine.VOICES_DIR}").mkdirs()

        // Same UID-pre-create dance for the smart-turn model directory
        // so `adb push` lands in a path the JVM can traverse.
        File(getExternalFilesDir(null), SmartTurnClassifier.DIR_NAME).mkdirs()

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

        // Force the TTS-backend preference back to ElevenLabs at every
        // app start. The dialog's mid-session toggle still works (it
        // writes the pref + calls [RoutingTtsEngine.reload]), but a
        // fresh launch always begins with the cloud path so the user
        // doesn't have to re-opt-in after a one-off "system only" test.
        // The voice-ID pref ([PREF_ELEVENLABS_VOICE_ID]) persists
        // normally — only the backend choice resets.
        getSharedPreferences(ChatViewModel.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(ChatViewModel.PREF_TTS_BACKEND, RoutingTtsEngine.BACKEND_ELEVENLABS)
            .apply()

        // Preload TTS at app start so the first voice-mode entry doesn't
        // pay session-create + warm-up costs. ChatViewModel awaits
        // [ttsInitJob] before using the engine, so a user who enters
        // voice mode before init finishes still gets the right answer —
        // they just wait the same time they would have anyway, only the
        // wait happens earlier. [RoutingTtsEngine.fromContext] reads the
        // ElevenLabs API key from BuildConfig and the user's TTS-backend
        // preference from SharedPreferences before deciding which
        // children to construct.
        tts = RoutingTtsEngine.fromContext(this)
        ttsInitJob = appScope.async { tts.initialize() }

        // Smart-turn lives parallel to TTS init: the ONNX session
        // creation runs ~50–200 ms cold and we want it ready before the
        // first voice turn finishes (the classifier doesn't fire on
        // turn 1 anyway since SPEAKING starts after the first reply).
        // Eager warm-up here means the model is hot by the time the
        // user backchannels for the first time.
        smartTurn = SmartTurnClassifier(this)
        appScope.launch { smartTurn.initialize() }
    }
}
