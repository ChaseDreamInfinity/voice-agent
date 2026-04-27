package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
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

    suspend fun initialize(): Boolean = suspendCancellableCoroutine { cont ->
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                // Default to the device locale so first utterance matches the
                // user's likely language. ChatViewModel calls setLanguage()
                // per turn after running ML Kit LID on the model's reply.
                tts?.language = Locale.getDefault()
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
                        if (id == lastUtteranceId) onDoneCallback?.invoke()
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
        val id = if (isLast) lastUtteranceId else UUID.randomUUID().toString()
        tts?.speak(chunk, TextToSpeech.QUEUE_ADD, null, id)
    }

    fun stop() {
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
