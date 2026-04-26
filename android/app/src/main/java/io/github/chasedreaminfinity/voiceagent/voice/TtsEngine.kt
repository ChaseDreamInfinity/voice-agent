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
                tts?.language = Locale.US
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
        private val SENTENCE_END = Regex("[.!?](?:\\s|$)")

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
