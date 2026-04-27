package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

class TtsEngine(private val context: Context) {

    private var tts: TextToSpeech? = null
    private var onDoneCallback: (() -> Unit)? = null
    private val lastUtteranceId = "LAST"

    // Set true by stop() so the completion callback (which fires via onError
    // on a stopped utterance) doesn't re-arm the mic during a barge-in.
    // Cleared on the next speak(..., isLast = true) so normal turns work
    // unchanged. @Volatile because stop() runs on the caller thread (Main)
    // while the listener fires on TTS internals.
    //
    // Residual race: Android's UtteranceProgressListener delivery is best-
    // effort; if onError for the stop()-aborted utterance is delivered
    // *after* the next turn's speak(isLast=true) has already cleared the
    // flag, the old utterance's "completion" can fire onDoneCallback and
    // double-arm the mic. In practice the new turn's transcribe pass takes
    // ~hundreds of ms (much longer than TTS callback delivery), so the flag
    // is still set when the late onError arrives. Don't remove this flag
    // assuming onError is always delivered before stop() returns — it isn't.
    @Volatile private var suppressOnDone: Boolean = false

    suspend fun initialize(): Boolean = suspendCancellableCoroutine { cont ->
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                // Default to the device locale so first utterance matches the
                // user's likely language. ChatViewModel calls setLanguage()
                // per turn after running ML Kit LID on the model's reply.
                tts?.language = Locale.getDefault()
                // Route TTS through the voice-communication audio stream so
                // the platform's hardware AEC (engaged by AudioRecord's
                // VOICE_COMMUNICATION source) actually sees the playback as
                // its far-end reference signal. With the default media-stream
                // routing, the AEC is attached but inert — TTS leaks back
                // through the mic and triggers false barge-in (verified on
                // S26+: every "Barge-in detected during SPEAKING" log line
                // followed by an [unintelligible audio] transcript was the
                // assistant hearing itself). USAGE_VOICE_COMMUNICATION is
                // the only USAGE the Snapdragon HAL treats as the AEC
                // far-end; USAGE_ASSISTANT is semantically correct but the
                // HAL doesn't pair it with the AEC reference path.
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) = completeIfLast(utteranceId)
                    // The abstract member is the deprecated single-arg form; the
                    // (utteranceId, errorCode) overload's default delegates to this one.
                    // Route errors to the same completion path so the voice state machine
                    // doesn't hang waiting for an onDone that will never come (e.g. when
                    // tts.speak("") is called — see CLAUDE.md TTS notes).
                    @Deprecated("Required override; new code reads errorCode via the 2-arg overload.")
                    override fun onError(utteranceId: String?) = completeIfLast(utteranceId)

                    private fun completeIfLast(id: String?) {
                        if (id != lastUtteranceId) return
                        if (suppressOnDone) {
                            // Barge-in path: stop() set the flag so the
                            // mic-re-arm callback doesn't double-fire
                            // alongside the new turn ChatViewModel just
                            // started. Don't clear the flag here — the
                            // next speak(isLast=true) will reset it.
                            return
                        }
                        onDoneCallback?.invoke()
                    }
                })
                cont.resume(true)
            } else {
                cont.resume(false)
            }
        }
    }

    /**
     * Try to switch the TTS voice to [locale]. Returns true if a voice for
     * the requested language is installed and active; false on
     * `LANG_MISSING_DATA` / `LANG_NOT_SUPPORTED`. On a false return, most
     * TTS engines leave the previously-selected locale in place — speech
     * keeps working in the prior language rather than failing silently.
     */
    fun setLanguage(locale: Locale): Boolean {
        val status = tts?.setLanguage(locale) ?: return false
        return status == TextToSpeech.LANG_AVAILABLE ||
            status == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            status == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
    }

    /**
     * BCP-47 tag overload of [setLanguage] that normalizes ambiguous tags
     * before calling Android TTS. ML Kit Language Identification often
     * returns just `"zh"` for Chinese with no script subtag, but
     * `Locale.forLanguageTag("zh")` doesn't match any installed TTS voice on
     * Samsung's bundled engine — the result is silent fallback to the
     * previous (English) voice. Map `zh` / `zh-Hans` → Simplified Chinese
     * (zh-CN) and `zh-Hant` → Traditional Chinese (zh-TW) so the engine
     * actually finds a voice.
     */
    fun setLanguageTag(tag: String): Boolean = setLanguage(normalizeLocale(tag))

    private fun normalizeLocale(tag: String): Locale = when (tag.lowercase()) {
        "zh", "zh-hans", "zh-cn" -> Locale.SIMPLIFIED_CHINESE
        "zh-hant", "zh-tw", "zh-hk" -> Locale.TRADITIONAL_CHINESE
        else -> Locale.forLanguageTag(tag)
    }

    /** Feed a sentence chunk. [isLast] triggers the done callback after this chunk finishes. */
    fun speak(chunk: String, isLast: Boolean = false) {
        // Clear the barge-in suppression on the queueing of a new last-chunk
        // so the next normal turn's onDone fires the mic re-arm.
        if (isLast) suppressOnDone = false
        val id = if (isLast) lastUtteranceId else UUID.randomUUID().toString()
        tts?.speak(chunk, TextToSpeech.QUEUE_ADD, null, id)
    }

    /**
     * Halt TTS immediately and suppress the completion callback that would
     * otherwise fire (TextToSpeech.stop() routes the in-flight utterance
     * through onError, which our listener funnels into completeIfLast — see
     * CLAUDE.md TTS notes). Used by ChatViewModel's barge-in handler so the
     * mic-re-arm callback doesn't race the new turn the user just started.
     */
    fun stop() {
        suppressOnDone = true
        tts?.stop()
    }

    fun setOnDone(callback: () -> Unit) {
        onDoneCallback = callback
    }

    fun shutdown() {
        tts?.shutdown()
        tts = null
    }

    companion object {
        // ASCII terminators require trailing whitespace or end-of-string so
        // we don't split mid-decimal ("3.14"). CJK terminators (。！？) are
        // unambiguous on their own and don't take trailing whitespace, so we
        // match them anywhere — without this branch, Chinese / Japanese /
        // Korean replies never produce sentences and TTS language detection
        // never fires (resulting in CJK text being read with the device's
        // default voice).
        private val SENTENCE_END = Regex("(?:[.!?](?:\\s|$))|[。！？]")

        /** Splits streaming tokens into sentence chunks for low-latency TTS. */
        fun extractSentences(buffer: StringBuilder): List<String> {
            val sentences = mutableListOf<String>()
            var match = SENTENCE_END.find(buffer)
            while (match != null) {
                val end = match.range.last + 1
                sentences.add(buffer.substring(0, end).trim())
                buffer.delete(0, end)
                match = SENTENCE_END.find(buffer)
            }
            return sentences
        }
    }
}
