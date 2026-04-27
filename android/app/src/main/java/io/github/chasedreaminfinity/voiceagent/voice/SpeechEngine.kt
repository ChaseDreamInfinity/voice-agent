package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

// SpeechRecognizer MUST be created and used on the main thread.
// Call createOnMainThread() from the UI thread / Activity.

class SpeechEngine(private val context: Context) {

    private var recognizer: SpeechRecognizer? = null

    sealed interface SpeechEvent {
        data class Partial(val text: String) : SpeechEvent
        data class Final(val text: String) : SpeechEvent
        data class Error(val code: Int) : SpeechEvent
    }

    private val _events = Channel<SpeechEvent>(Channel.UNLIMITED)
    val events = _events.receiveAsFlow()

    fun createOnMainThread() {
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull() ?: return
                    _events.trySend(SpeechEvent.Partial(partial))
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull() ?: return
                    _events.trySend(SpeechEvent.Final(text))
                }

                override fun onError(error: Int) {
                    _events.trySend(SpeechEvent.Error(error))
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
        }
    }

    /**
     * Open the mic for one utterance. [language] is a BCP-47 tag (e.g. "en",
     * "fr", "zh-Hans"); when null, the recognizer uses the device's system
     * language. ChatViewModel passes the language identified from the
     * previous transcript so cross-language conversations stay coherent.
     */
    fun startListening(language: String? = null) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            if (language != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
        }
        recognizer?.startListening(intent)
    }

    fun stopListening() {
        recognizer?.stopListening()
    }

    fun destroy() {
        recognizer?.destroy()
        recognizer = null
        _events.close()
    }
}
