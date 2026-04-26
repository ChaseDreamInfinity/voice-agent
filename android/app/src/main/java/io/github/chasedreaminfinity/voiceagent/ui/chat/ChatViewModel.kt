package io.github.chasedreaminfinity.voiceagent.ui.chat

import android.app.Application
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ChatUiState(
    val messages: List<Message> = emptyList(),
    val isLoading: Boolean = false,
    val modelPath: String = "",
    val modelReady: Boolean = false,
    val error: String? = null,
    val isRecording: Boolean = false,
    val partialTranscript: String = "",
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
        _state.update { it.copy(messages = it.messages + userMsg + assistantMsg, isLoading = true) }

        viewModelScope.launch {
            val sb = StringBuilder()
            try {
                withContext(Dispatchers.IO) {
                    agent.run(text, history.toList()).collect { token ->
                        sb.append(token)
                        _state.update { s ->
                            val updated = s.messages.toMutableList().also {
                                it[it.lastIndex] = assistantMsg.copy(text = sb.toString())
                            }
                            s.copy(messages = updated)
                        }
                    }
                }
                history.add(text to sb.toString())
            } catch (e: Exception) {
                _state.update { s ->
                    val updated = s.messages.toMutableList().also {
                        it[it.lastIndex] = assistantMsg.copy(text = "[Error: ${e.message}]")
                    }
                    s.copy(messages = updated)
                }
            }
            _state.update { it.copy(isLoading = false) }
        }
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
                            is SpeechEngine.SpeechEvent.Error ->
                                _state.update { it.copy(isRecording = false, partialTranscript = "") }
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
        speech.destroy()
        llm.close()
    }
}
