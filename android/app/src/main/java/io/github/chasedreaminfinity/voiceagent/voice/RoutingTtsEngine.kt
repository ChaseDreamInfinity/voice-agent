package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.util.Log
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Picks between [SystemTtsEngine] (Android `TextToSpeech`) and
 * [KokoroTtsEngine] (on-device Kokoro ONNX) per-locale, per turn.
 *
 * Routing rule: English (`en*`) → Kokoro **when [KokoroTtsEngine.initialize]
 * succeeds**; otherwise (and for every non-English tag) → System TTS.
 * The decision is locked at first-sentence LID time inside ChatViewModel —
 * mid-stream language flips aren't handled because ML Kit LID is
 * empirically stable over a multi-sentence reply.
 *
 * `setOnDone` is forwarded to **both** children so whichever one ends up
 * playing the final utterance can fire the same mic-re-arm callback. The
 * inactive engine never receives any speak calls and so never fires it.
 */
class RoutingTtsEngine(
    private val systemTts: TtsEngineApi,
    private val kokoroTts: TtsEngineApi,
) : TtsEngineApi {

    constructor(context: Context) : this(
        systemTts = SystemTtsEngine(context),
        kokoroTts = KokoroTtsEngine(context),
    )

    @Volatile private var active: TtsEngineApi = systemTts
    @Volatile private var kokoroAvailable: Boolean = false
    @Volatile private var systemAvailable: Boolean = false

    /**
     * Initialize both children in parallel. Returns true if at least the
     * system engine came up (Kokoro is opt-in via adb-pushed files; its
     * absence is normal). The system path is the fallback floor — if it
     * fails, the device has no usable TTS and the routing layer reports
     * that to the caller.
     */
    override suspend fun initialize(): Boolean = coroutineScope {
        val sysJob = async { systemTts.initialize() }
        val kokoroJob = async { kokoroTts.initialize() }
        systemAvailable = sysJob.await()
        kokoroAvailable = kokoroJob.await()
        Log.i(
            TAG,
            "router init: system=$systemAvailable, kokoro=$kokoroAvailable",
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
    }
}
