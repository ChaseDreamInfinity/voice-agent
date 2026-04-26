package io.github.chasedreaminfinity.voiceagent.ui.chat

import android.app.Application
import android.speech.SpeechRecognizer
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.chasedreaminfinity.voiceagent.VoiceAgentApp
import io.github.chasedreaminfinity.voiceagent.engine.AgentEngine
import io.github.chasedreaminfinity.voiceagent.engine.LlmEngine
import io.github.chasedreaminfinity.voiceagent.engine.Models
import io.github.chasedreaminfinity.voiceagent.model.Message
import io.github.chasedreaminfinity.voiceagent.voice.SpeechEngine
import io.github.chasedreaminfinity.voiceagent.voice.TtsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class VoicePhase { IDLE, LISTENING, THINKING, SPEAKING }

data class ChatUiState(
    val messages: List<Message> = emptyList(),
    val isLoading: Boolean = false,
    val modelPath: String = "",
    val modelReady: Boolean = false,
    val error: String? = null,
    val isRecording: Boolean = false,
    val partialTranscript: String = "",
    val voiceModeActive: Boolean = false,
    val voicePhase: VoicePhase = VoicePhase.IDLE,
)

class ChatViewModel(
    application: Application,
    private val llm: LlmEngine,
    private val agent: AgentEngine,
) : AndroidViewModel(application) {

    companion object {
        fun factory(app: VoiceAgentApp): ViewModelProvider.Factory = viewModelFactory {
            initializer { ChatViewModel(app, app.llm, app.agent) }
        }
    }

    private val _state = MutableStateFlow(
        ChatUiState(
            modelPath = getApplication<Application>().getExternalFilesDir(null)?.absolutePath +
                "/${Models.current.fileName}"
        )
    )
    val state: StateFlow<ChatUiState> = _state

    private val history = mutableListOf<Pair<String, String>>()

    private val speech = SpeechEngine(getApplication())
    private var speechReady = false

    private var tts: TtsEngine? = null
    private var ttsReady = false

    init {
        // Auto-load the model on app start so the chat UI is usable immediately
        // (no manual "Load Model" tap required during UI debugging).
        if (!llm.isReady) loadModel()
    }

    fun updateModelPath(path: String) {
        _state.update { it.copy(modelPath = path) }
    }

    fun loadModel() {
        val path = _state.value.modelPath
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                if (!java.io.File(path).exists()) {
                    error("Model file not found: $path")
                }
                withContext(Dispatchers.IO) { llm.initialize(path) }
                _state.update { it.copy(isLoading = false, modelReady = true) }
            } catch (e: Exception) {
                _state.update { it.copy(isLoading = false, error = e.message) }
            }
        }
    }

    fun clearMessages() {
        history.clear()
        llm.resetConversation()
        _state.update { it.copy(messages = emptyList()) }
    }

    fun sendMessage(text: String) {
        if (text.isBlank() || !llm.isReady) return

        val userMsg = Message(role = Message.Role.USER, text = text)
        val assistantMsg = Message(role = Message.Role.ASSISTANT, text = "")
        _state.update {
            it.copy(
                messages = it.messages + userMsg + assistantMsg,
                isLoading = true,
                voicePhase = if (it.voiceModeActive) VoicePhase.THINKING else it.voicePhase,
            )
        }

        viewModelScope.launch {
            val visibleSb = StringBuilder()
            val ttsSb = StringBuilder()
            try {
                withContext(Dispatchers.IO) {
                    agent.run(text, history.toList()).collect { token ->
                        visibleSb.append(token)
                        // Re-read voice-mode each iteration so a user-initiated
                        // exitVoiceMode halts further TTS queueing. tts.stop()
                        // alone doesn't help — subsequent QUEUE_ADD calls refill
                        // the queue and audio resumes after the user hit "Close".
                        if (_state.value.voiceModeActive) {
                            ttsSb.append(token)
                            val sentences = TtsEngine.extractSentences(ttsSb)
                            if (sentences.isNotEmpty()) {
                                if (_state.value.voicePhase == VoicePhase.THINKING) {
                                    _state.update { it.copy(voicePhase = VoicePhase.SPEAKING) }
                                }
                                sentences.forEach { tts?.speak(it, isLast = false) }
                            }
                        }
                        _state.update { s ->
                            val updated = s.messages.toMutableList().also {
                                it[it.lastIndex] = assistantMsg.copy(text = visibleSb.toString())
                            }
                            s.copy(messages = updated)
                        }
                    }
                }
                history.add(text to visibleSb.toString())

                if (_state.value.voiceModeActive) {
                    // Empty string routes to onError; TtsEngine routes both onDone
                    // and onError to the completion callback, so the state machine
                    // wouldn't hang — but " " keeps the semantics clean.
                    val tail = ttsSb.toString().trim()
                    tts?.speak(if (tail.isEmpty()) " " else tail, isLast = true)
                    if (_state.value.voicePhase == VoicePhase.THINKING) {
                        _state.update { it.copy(voicePhase = VoicePhase.SPEAKING) }
                    }
                }
            } catch (e: Exception) {
                _state.update { s ->
                    val updated = s.messages.toMutableList().also {
                        it[it.lastIndex] = assistantMsg.copy(text = "[Error: ${e.message}]")
                    }
                    s.copy(messages = updated)
                }
                if (_state.value.voiceModeActive) {
                    _state.update { it.copy(voicePhase = VoicePhase.LISTENING) }
                    startRecording()
                }
            }
            _state.update { it.copy(isLoading = false) }
        }
    }

    fun enterVoiceMode() {
        viewModelScope.launch {
            if (!ttsReady) {
                val engine = TtsEngine(getApplication())
                val ok = engine.initialize()
                if (!ok) {
                    _state.update { it.copy(error = "TTS unavailable on this device") }
                    return@launch
                }
                // onDone fires on the TTS internal thread — bounce to Main before
                // touching SpeechRecognizer (CLAUDE.md TTS-thread gotcha).
                engine.setOnDone {
                    viewModelScope.launch(Dispatchers.Main) { onSpeakingFinished() }
                }
                tts = engine
                ttsReady = true
            }
            _state.update {
                it.copy(voiceModeActive = true, voicePhase = VoicePhase.LISTENING)
            }
            startRecording()
        }
    }

    fun exitVoiceMode() {
        tts?.stop()
        speech.stopListening()
        _state.update {
            it.copy(
                voiceModeActive = false,
                voicePhase = VoicePhase.IDLE,
                isRecording = false,
                partialTranscript = "",
            )
        }
    }

    private fun onSpeakingFinished() {
        if (!_state.value.voiceModeActive) return
        _state.update { it.copy(voicePhase = VoicePhase.LISTENING) }
        startRecording()
    }

    fun startRecording() {
        viewModelScope.launch(Dispatchers.Main) {
            if (!speechReady) {
                speech.createOnMainThread()
                speechReady = true
                launch {
                    speech.events.collect { event ->
                        when (event) {
                            is SpeechEngine.SpeechEvent.Partial ->
                                _state.update { it.copy(partialTranscript = event.text) }
                            is SpeechEngine.SpeechEvent.Final -> {
                                val transcript = event.text
                                _state.update { it.copy(isRecording = false, partialTranscript = "") }
                                if (transcript.isNotBlank()) sendMessage(transcript)
                            }
                            is SpeechEngine.SpeechEvent.Error -> {
                                _state.update { it.copy(isRecording = false, partialTranscript = "") }
                                if (_state.value.voiceModeActive) {
                                    when (event.code) {
                                        SpeechRecognizer.ERROR_NO_MATCH,
                                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                                            startRecording()
                                        else -> {
                                            _state.update { it.copy(error = "Voice error (code ${event.code})") }
                                            exitVoiceMode()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            speech.startListening()
            _state.update { it.copy(isRecording = true, partialTranscript = "") }
        }
    }

    fun stopRecording() {
        speech.stopListening()
        _state.update { it.copy(isRecording = false, partialTranscript = "") }
    }

    override fun onCleared() {
        tts?.shutdown()
        speech.destroy()
        llm.close()
    }
}
