package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.util.Log
import io.github.chasedreaminfinity.voiceagent.BuildConfig
import io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Picks among three TTS backends per turn:
 *
 *  1. [ElevenLabsTtsEngine] — cloud, default for **every** locale when
 *     `BuildConfig.ELEVENLABS_API_KEY` is set and the user hasn't opted
 *     out. Falls back to system TTS automatically (per-turn-sticky) on
 *     any HTTP failure.
 *  2. [KokoroTtsEngine] — on-device Kokoro ONNX, English only, behind
 *     the [KOKORO_ENABLED] feature flag. Only consulted when ElevenLabs
 *     is unavailable AND the detected language is `en*`.
 *  3. [SystemTtsEngine] — Android `TextToSpeech`. The fallback floor;
 *     used whenever the higher-priority engines are unavailable for
 *     this turn.
 *
 * Decisions are locked at first-sentence LID time inside ChatViewModel
 * — mid-stream language flips aren't handled because ML Kit LID is
 * empirically stable across a multi-sentence reply.
 *
 * `setOnDone` is forwarded to all three children so whichever one ends
 * up playing the final utterance can fire the same mic-re-arm callback.
 *
 * **Per-turn sticky fallback**: when the active ElevenLabs engine
 * reports a failure mid-turn (via [onElevenLabsFallback]), the rest of
 * the turn is routed to system TTS to avoid a mid-reply voice swap.
 * The flag is cleared at the next [setLanguageTag] / [setLanguage]
 * call (which fires once per turn at first-sentence LID time).
 */
class RoutingTtsEngine(
    private val systemTts: TtsEngineApi,
    private val kokoroTts: TtsEngineApi,
    // Pluggable so unit tests can inject a TtsEngineApi double; the
    // production builder ([fromContext]) always supplies an
    // ElevenLabsTtsEngine. The TtsEngineApi-typed override exists for
    // tests; production code reads voiceId via [reload]/[setVoiceId]
    // when this is the concrete engine.
    private val elevenLabsTts: TtsEngineApi? = null,
    private val kokoroEnabled: Boolean = KOKORO_ENABLED,
    elevenLabsEnabled: Boolean = false,
) : TtsEngineApi {

    @Volatile private var active: TtsEngineApi = systemTts
    @Volatile private var kokoroAvailable: Boolean = false
    @Volatile private var systemAvailable: Boolean = false
    @Volatile private var elevenLabsAvailable: Boolean = false
    @Volatile private var elevenLabsEnabled: Boolean = elevenLabsEnabled
    @Volatile private var stickyFallbackThisTurn: Boolean = false
    @Volatile private var lastLanguageTag: String? = null

    /**
     * Initialize every configured child in parallel. Returns true if at
     * least the system engine came up — that's the floor; if it fails
     * the device has no usable TTS path. ElevenLabs / Kokoro are opt-in
     * and their absence is normal: missing API key, missing model
     * files, etc.
     */
    override suspend fun initialize(): Boolean = coroutineScope {
        val sysJob = async { systemTts.initialize() }
        // Initialize ElevenLabs whenever the engine exists (i.e. an API
        // key was configured at build time), independent of the user's
        // backend toggle. Decoupling availability from preference lets
        // [reload] flip the toggle on at runtime without paying init
        // cost in the user-action path.
        val elevenJob = elevenLabsTts?.let { async { it.initialize() } }
        val kokoroJob = if (kokoroEnabled) async { kokoroTts.initialize() } else null

        systemAvailable = sysJob.await()
        elevenLabsAvailable = elevenJob?.await() ?: false
        kokoroAvailable = kokoroJob?.await() ?: false
        if (!kokoroEnabled) Log.i(TAG, "Kokoro disabled by feature flag")

        Log.i(
            TAG,
            "router init: system=$systemAvailable, elevenlabs=$elevenLabsAvailable, " +
                "kokoro=$kokoroAvailable",
        )
        systemAvailable
    }

    override fun setLanguage(locale: Locale): Boolean {
        // First call of a new turn — clear any sticky-fallback from the
        // previous turn so ElevenLabs gets re-tried.
        stickyFallbackThisTurn = false
        val pick = pickEngine(locale.language)
        active = pick
        return pick.setLanguage(locale)
    }

    override fun setLanguageTag(tag: String): Boolean {
        stickyFallbackThisTurn = false
        lastLanguageTag = tag
        val pick = pickEngine(tag)
        active = pick
        return pick.setLanguageTag(tag)
    }

    private fun pickEngine(tagOrLanguage: String): TtsEngineApi {
        if (elevenLabsEnabled && elevenLabsAvailable && elevenLabsTts != null && !stickyFallbackThisTurn) {
            return elevenLabsTts
        }
        if (kokoroAvailable && tagOrLanguage.lowercase().startsWith("en")) {
            return kokoroTts
        }
        return systemTts
    }

    /**
     * Called by [ElevenLabsTtsEngine] when a sentence's HTTP request
     * fails. Flips the per-turn sticky flag and re-routes the rest of
     * this turn through whatever engine is next-best for the locked
     * locale. Re-runs [setLanguageTag] on the new active engine so the
     * locale is installed before the next [speak] call.
     */
    internal fun onElevenLabsFallback() {
        if (stickyFallbackThisTurn) return
        stickyFallbackThisTurn = true
        Log.w(TAG, "ElevenLabs failure — sticky fallback for this turn")
        val locale = lastLanguageTag ?: "en"
        val pick = pickEngine(locale)
        active = pick
        pick.setLanguageTag(locale)
    }

    override fun speak(chunk: String, isLast: Boolean) = active.speak(chunk, isLast)

    override fun stop() = active.stop()

    override fun setOnDone(callback: () -> Unit) {
        // Every child gets the callback; only the active one ever fires
        // it because only the active one receives speak calls.
        systemTts.setOnDone(callback)
        kokoroTts.setOnDone(callback)
        elevenLabsTts?.setOnDone(callback)
    }

    override fun shutdown() {
        try { systemTts.shutdown() } catch (_: Exception) {}
        try { kokoroTts.shutdown() } catch (_: Exception) {}
        try { elevenLabsTts?.shutdown() } catch (_: Exception) {}
    }

    /**
     * Re-read user prefs (backend choice + voice ID) and apply them on
     * the next turn. Called by the settings dialog when the user
     * toggles backend or switches voice. Lazy — takes effect at the
     * next [setLanguageTag] call. Safe to call from the Main thread.
     */
    fun reload(context: Context) {
        val prefs = context.getSharedPreferences(ChatViewModel.PREFS, Context.MODE_PRIVATE)
        val backend = prefs.getString(ChatViewModel.PREF_TTS_BACKEND, BACKEND_ELEVENLABS)
            ?: BACKEND_ELEVENLABS
        val voiceId = prefs.getString(
            ChatViewModel.PREF_ELEVENLABS_VOICE_ID,
            ElevenLabsVoices.DEFAULT_VOICE_ID,
        ) ?: ElevenLabsVoices.DEFAULT_VOICE_ID
        val modelId = prefs.getString(
            ChatViewModel.PREF_ELEVENLABS_MODEL,
            ElevenLabsModels.DEFAULT_MODEL_ID,
        ) ?: ElevenLabsModels.DEFAULT_MODEL_ID

        val newEnabled = backend == BACKEND_ELEVENLABS &&
            elevenLabsTts != null &&
            elevenLabsAvailable
        if (newEnabled != elevenLabsEnabled) {
            Log.i(TAG, "reload: elevenLabsEnabled $elevenLabsEnabled → $newEnabled")
            elevenLabsEnabled = newEnabled
        }
        val concrete = elevenLabsTts as? ElevenLabsTtsEngine
        concrete?.setVoiceId(voiceId)
        concrete?.setModelId(modelId)
    }

    companion object {
        private const val TAG = "RoutingTtsEngine"
        const val BACKEND_ELEVENLABS = "elevenlabs"
        const val BACKEND_SYSTEM = "system"

        /**
         * Compile-time feature flag for the Kokoro on-device English TTS
         * path. `false` = Kokoro init is skipped entirely; English routes
         * to ElevenLabs (when available) or the system engine.
         */
        const val KOKORO_ENABLED: Boolean = false

        /**
         * Build a router from app context. Reads ElevenLabs API key from
         * [BuildConfig], backend preference + voice ID from
         * [android.content.SharedPreferences], and constructs the right
         * children. Used by [io.github.chasedreaminfinity.voiceagent.VoiceAgentApp].
         */
        fun fromContext(context: Context): RoutingTtsEngine {
            val prefs = context.getSharedPreferences(
                ChatViewModel.PREFS,
                Context.MODE_PRIVATE,
            )
            val backend = prefs.getString(
                ChatViewModel.PREF_TTS_BACKEND,
                BACKEND_ELEVENLABS,
            ) ?: BACKEND_ELEVENLABS
            val voiceId = prefs.getString(
                ChatViewModel.PREF_ELEVENLABS_VOICE_ID,
                ElevenLabsVoices.DEFAULT_VOICE_ID,
            ) ?: ElevenLabsVoices.DEFAULT_VOICE_ID
            // An absent PREF_ELEVENLABS_MODEL means either a fresh
            // install or a user upgrading from a build before the model
            // picker existed. Both should default to whatever
            // [ElevenLabsModels.DEFAULT_MODEL_ID] currently is —
            // intentionally promoting prior installs to the new
            // default rather than pinning them to the previous literal.
            val modelId = prefs.getString(
                ChatViewModel.PREF_ELEVENLABS_MODEL,
                ElevenLabsModels.DEFAULT_MODEL_ID,
            ) ?: ElevenLabsModels.DEFAULT_MODEL_ID

            val sys = SystemTtsEngine(context)
            val kok = KokoroTtsEngine(context)
            val apiKey = BuildConfig.ELEVENLABS_API_KEY
            val elevenLabsRequested = backend == BACKEND_ELEVENLABS && apiKey.isNotBlank()

            // The shell's onElevenLabsFallback is internal so the child's
            // failure callback can flip routing back to system TTS.
            lateinit var router: RoutingTtsEngine
            val eleven: ElevenLabsTtsEngine? = if (apiKey.isNotBlank()) {
                ElevenLabsTtsEngine(
                    apiKey = apiKey,
                    voiceId = voiceId,
                    modelId = modelId,
                    onFallbackNeeded = { router.onElevenLabsFallback() },
                )
            } else null
            router = RoutingTtsEngine(
                systemTts = sys,
                kokoroTts = kok,
                elevenLabsTts = eleven,
                kokoroEnabled = KOKORO_ENABLED,
                elevenLabsEnabled = elevenLabsRequested,
            )
            return router
        }
    }
}
