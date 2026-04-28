package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.util.Log
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Picks between [SystemTtsEngine] (Android `TextToSpeech`) and
 * [KokoroTtsEngine] (on-device Kokoro ONNX) per-locale, per turn.
 *
 * Routing rule: English (`en*`) → Kokoro **when [KokoroTtsEngine.initialize]
 * succeeds AND the [KOKORO_ENABLED] feature flag is true**; otherwise (and
 * for every non-English tag) → System TTS. The decision is locked at
 * first-sentence LID time inside ChatViewModel — mid-stream language
 * flips aren't handled because ML Kit LID is empirically stable over a
 * multi-sentence reply.
 *
 * `setOnDone` is forwarded to **both** children so whichever one ends up
 * playing the final utterance can fire the same mic-re-arm callback. The
 * inactive engine never receives any speak calls and so never fires it.
 *
 * **Feature flag**: [KOKORO_ENABLED] is currently `false` while the
 * Kokoro pipeline is being iterated on for accuracy / latency / pause.
 * When disabled, [KokoroTtsEngine.initialize] is **never called** — no
 * model load, no warm-up, no AudioTrack — so flipping the flag costs
 * nothing on the system-TTS path. Set [KOKORO_ENABLED] to `true` to
 * test the on-device path on a build.
 */
class RoutingTtsEngine(
    private val systemTts: TtsEngineApi,
    private val kokoroTts: TtsEngineApi,
    private val kokoroEnabled: Boolean = KOKORO_ENABLED,
) : TtsEngineApi {

    constructor(context: Context, kokoroEnabled: Boolean = KOKORO_ENABLED) : this(
        systemTts = SystemTtsEngine(context),
        kokoroTts = KokoroTtsEngine(context),
        kokoroEnabled = kokoroEnabled,
    )

    @Volatile private var active: TtsEngineApi = systemTts
    @Volatile private var kokoroAvailable: Boolean = false
    @Volatile private var systemAvailable: Boolean = false

    /**
     * Initialize both children in parallel. Returns true if at least the
     * system engine came up (Kokoro is opt-in via adb-pushed files; its
     * absence is normal). The system path is the fallback floor — if it
     * fails, the device has no usable TTS and the routing layer reports
     * that to the caller. When [kokoroEnabled] is false, Kokoro init is
     * skipped entirely so the ~1 s warm-up cost is not paid.
     */
    override suspend fun initialize(): Boolean = coroutineScope {
        val sysJob = async { systemTts.initialize() }
        systemAvailable = sysJob.await()
        kokoroAvailable = if (kokoroEnabled) {
            async { kokoroTts.initialize() }.await()
        } else {
            Log.i(TAG, "Kokoro disabled by feature flag; using system TTS for English")
            false
        }
        Log.i(
            TAG,
            "router init: system=$systemAvailable, kokoro=$kokoroAvailable" +
                if (!kokoroEnabled) " (kokoro flag off)" else "",
        )
        Profiler.event(
            "tts.router.init",
            "system=$systemAvailable kokoro=$kokoroAvailable kokoroFlag=$kokoroEnabled",
        )
        systemAvailable
    }

    override fun setLanguage(locale: Locale): Boolean {
        val pick = pickEngine(locale.language)
        active = pick
        return pick.setLanguage(locale)
    }

    override fun setLanguageTag(tag: String): Boolean {
        val pick = pickEngine(tag)
        active = pick
        return pick.setLanguageTag(tag)
    }

    private fun pickEngine(tagOrLanguage: String): TtsEngineApi =
        if (kokoroAvailable && tagOrLanguage.lowercase().startsWith("en")) kokoroTts else systemTts

    override fun speak(chunk: String, isLast: Boolean) = active.speak(chunk, isLast)

    override fun stop() = active.stop()

    override fun setOnDone(callback: () -> Unit) {
        // Both children get the callback; only the active one ever fires
        // it because only the active one receives speak calls.
        systemTts.setOnDone(callback)
        kokoroTts.setOnDone(callback)
    }

    override fun shutdown() {
        try { systemTts.shutdown() } catch (_: Exception) {}
        try { kokoroTts.shutdown() } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "RoutingTtsEngine"

        /**
         * Compile-time feature flag for the Kokoro on-device English TTS
         * path. `false` = English routes to [SystemTtsEngine] like every
         * other locale; Kokoro init is skipped entirely. `true` = English
         * routes to [KokoroTtsEngine] when its model files are present
         * on the device.
         *
         * Default `false` while the Kokoro pipeline is being iterated on
         * for accuracy / latency / inter-chunk pause behavior. Flip to
         * `true` to test the on-device path on a development build.
         */
        const val KOKORO_ENABLED: Boolean = false
    }
}
