package io.github.chasedreaminfinity.voiceagent.voice

import java.util.Locale

/**
 * Common contract for any TTS backend the voice-conversation pipeline can
 * drive. Three implementations exist:
 *
 *  * [ElevenLabsTtsEngine] — cloud HTTP streaming, default for all locales
 *    when an API key is configured.
 *  * [KokoroTtsEngine] — on-device Kokoro-82M ONNX, English only, behind
 *    the [RoutingTtsEngine.KOKORO_ENABLED] feature flag.
 *  * [SystemTtsEngine] — Android `TextToSpeech`, the fallback floor for
 *    every locale.
 *
 * [RoutingTtsEngine] picks among them per-locale at first-sentence LID
 * time. All implementations honor the same streaming + barge-in
 * semantics so [io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel]
 * doesn't care which one it's holding:
 *
 *  - [speak] queues sentence-level chunks; [isLast] = true triggers the
 *    completion callback registered with [setOnDone] after that final
 *    chunk finishes playing.
 *  - [stop] halts immediately and **must suppress** the completion
 *    callback for the in-flight final utterance — barge-in cancels the
 *    turn and starts a new one; firing the old turn's onDone would
 *    double-arm the mic.
 *  - [setLanguageTag] / [setLanguage] apply lazily, before the next
 *    [speak]. Returning false signals "this engine can't speak that
 *    locale" — for the system engine that means the Android TTS voice
 *    isn't installed; for Kokoro that means the language isn't English.
 */
interface TtsEngineApi {
    suspend fun initialize(): Boolean
    fun setLanguage(locale: Locale): Boolean
    fun setLanguageTag(tag: String): Boolean
    fun speak(chunk: String, isLast: Boolean = false)
    fun stop()
    fun setOnDone(callback: () -> Unit)
    fun shutdown()
}
