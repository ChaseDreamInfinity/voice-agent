package io.github.chasedreaminfinity.voiceagent.ui.chat

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.chasedreaminfinity.voiceagent.BuildConfig
import io.github.chasedreaminfinity.voiceagent.VoiceAgentApp
import io.github.chasedreaminfinity.voiceagent.engine.AgentEngine
import io.github.chasedreaminfinity.voiceagent.engine.Downloader
import io.github.chasedreaminfinity.voiceagent.engine.HistoryTurn
import io.github.chasedreaminfinity.voiceagent.engine.LlmEngine
import io.github.chasedreaminfinity.voiceagent.engine.ModelProfile
import io.github.chasedreaminfinity.voiceagent.engine.Models
import io.github.chasedreaminfinity.voiceagent.memory.EpisodeSummarizer
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore
import io.github.chasedreaminfinity.voiceagent.model.Message
import io.github.chasedreaminfinity.voiceagent.voice.AudioCaptureEngine
import io.github.chasedreaminfinity.voiceagent.voice.CameraEngine
import io.github.chasedreaminfinity.voiceagent.voice.ElevenLabsModels
import io.github.chasedreaminfinity.voiceagent.voice.ElevenLabsVoices
import io.github.chasedreaminfinity.voiceagent.voice.LanguageDetector
import io.github.chasedreaminfinity.voiceagent.voice.RoutingTtsEngine
import io.github.chasedreaminfinity.voiceagent.voice.SmartTurnClassifier
import io.github.chasedreaminfinity.voiceagent.voice.SpeechEngine
import io.github.chasedreaminfinity.voiceagent.voice.SentenceExtractor
import io.github.chasedreaminfinity.voiceagent.voice.TtsEngineApi
import io.github.chasedreaminfinity.voiceagent.voice.VoiceAudioRouting
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    val cameraActive: Boolean = false,
    val cameraIsFront: Boolean = false,
    val activeModel: ModelProfile = Models.current,
    val availableModels: List<ModelProfile> = Models.all,
    /**
     * Non-null while the in-app downloader is fetching a model file.
     * Cleared on success / failure / cancellation. Drives the
     * EmptyState's progress UI and the optional-features dialog rows.
     */
    val activeDownload: ActiveDownload? = null,
)

/** Snapshot of an in-flight or just-finished model download. */
data class ActiveDownload(
    val label: String,
    val bytesRead: Long,
    val totalBytes: Long?,
    val errorMessage: String? = null,
)

class ChatViewModel(
    application: Application,
    private val llm: LlmEngine,
    private val agent: AgentEngine,
    private val memory: MemoryStore,
) : AndroidViewModel(application) {

    companion object {
        fun factory(app: VoiceAgentApp): ViewModelProvider.Factory = viewModelFactory {
            initializer { ChatViewModel(app, app.llm, app.agent, app.memory) }
        }
        const val PREFS = "voice_agent"
        const val PREF_ACTIVE_MODEL = "active_model_file"
        // TTS backend choice: "elevenlabs" (default; auto-fallback to
        // system on HTTP failure) or "system" (force Android TextToSpeech).
        // Used by RoutingTtsEngine.fromContext() and reload().
        const val PREF_TTS_BACKEND = "tts_backend"
        const val PREF_ELEVENLABS_VOICE_ID = "elevenlabs_voice_id"
        const val PREF_ELEVENLABS_MODEL = "elevenlabs_model"
        // User-entered API key. Plain SharedPreferences (sandboxed per
        // app UID; allowBackup=false in the manifest blocks Google
        // Auto-Backup exfil). Takes precedence over BuildConfig at
        // runtime — see RoutingTtsEngine.fromContext + reload.
        const val PREF_ELEVENLABS_API_KEY = "elevenlabs_api_key"

        // Sentence-encoder download URLs (Xenova's pre-exported ONNX of
        // sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2).
        // Verified accessible via HEAD on 2026-05-01. Sizes also verified.
        const val ENCODER_MODEL_URL =
            "https://huggingface.co/Xenova/paraphrase-multilingual-MiniLM-L12-v2/resolve/main/onnx/model.onnx"
        const val ENCODER_TOKENIZER_URL =
            "https://huggingface.co/Xenova/paraphrase-multilingual-MiniLM-L12-v2/resolve/main/tokenizer.json"
        const val ENCODER_MODEL_BYTES = 470_268_510L
        const val ENCODER_TOKENIZER_BYTES = 17_082_913L

        // Shown in the user-side bubble while AgentEngine.run(audio) pass-1
        // (transcribe) is in flight. Replaced by the onTranscript callback as
        // soon as pass-1 completes; replaced by VOICE_FALLBACK in the catch
        // path if the transcribe stream itself threw.
        private const val VOICE_PLACEHOLDER = "🎙️ …"
        private const val VOICE_FALLBACK = "[voice message]"
        // Hold streamed assistant tokens out of TTS for this long (or until the
        // transcript callback fires, whichever first) so the user-side bubble
        // has a chance to update before the assistant starts speaking back.
        private const val TTS_GATE_MS = 500L
        // Wait this long after TTS reports done before reopening the mic.
        // Bounded settling window for room reverb / speaker tail buffer.
        private const val POST_TTS_SETTLING_MS = 300L
        // Master toggle for mid-TTS barge-in. When true the mic stays open
        // through SPEAKING and a sustained user utterance interrupts the
        // assistant; when false the legacy half-duplex behavior is in
        // effect (mic stopped during SPEAKING, re-armed after settling).
        // Flip to false if the Snapdragon hardware AEC turns out to leak
        // enough TTS through to trigger spurious barge-ins on this device.
        private const val BARGE_IN_DURING_SPEAKING = true
        // Sustained-voicing fast-path: if the user keeps talking past
        // this many ms after SpeechStart with no Final yet, treat as a
        // real interrupt without waiting for smart-turn to classify.
        // Long phrases ("wait, hold on, let me think") naturally hit
        // this threshold; backchannels never run this long.
        private const val INTERRUPT_HOLD_MS = 2000L
        // smart-turn sigmoid output > this → real turn (interrupt). At or
        // below → backchannel (drop). 0.5 matches the model's training-time
        // decision boundary (`prediction = 1 if probability > 0.5` in
        // smart-turn's reference predict.py). Going higher than that
        // empirically rejects too many real interrupts at conversational
        // volume — the captured PCM has TTS echo overlay (residual after
        // AEC), which softens the sigmoid output. If false-positive
        // backchannel-as-interrupt becomes a problem in the field, raise
        // back toward 0.55–0.6 and tune from logged scores.
        private const val BACKCHANNEL_THRESHOLD = 0.5f
        private const val TAG = "ChatViewModel"
    }

    private val _state = MutableStateFlow(
        ChatUiState(
            modelPath = getApplication<Application>().getExternalFilesDir(null)?.absolutePath +
                "/${Models.current.fileName}"
        )
    )
    val state: StateFlow<ChatUiState> = _state

    private val history = mutableListOf<HistoryTurn>()

    private val speech = SpeechEngine(getApplication())
    private var speechReady = false

    // Voice-conversation mode bypasses Android STT and feeds raw PCM directly
    // into Gemma's audio modality. Lazy-init mirrors `speechReady` so the
    // ONNX VAD model + AudioRecord aren't allocated for users who never
    // toggle voice mode.
    private var audioCapture: AudioCaptureEngine? = null
    private var audioCaptureReady = false

    // Tracks the in-flight voice turn so barge-in can cancel it. Reassigned
    // each time sendAudioMessage launches a new turn; cancelled by the
    // SpeechStart handler when VAD detects user speech during THINKING or
    // SPEAKING. null when no turn is in flight.
    private var inFlightTurn: Job? = null

    // Marks when the latest SpeechStart-during-SPEAKING fired. Used by the
    // sustained-voicing fast-path: if the user is still actively voicing
    // INTERRUPT_HOLD_MS after this timestamp, fire barge-in directly without
    // waiting for smart-turn. Reset to -1 by Final (utterance ended) and by
    // executeBargeIn / exitVoiceMode (cleanup).
    @Volatile private var bargeInCandidateStartMs: Long = -1L

    // Vision channel: lazy-created on first cameraActive=true. Lifecycle is
    // bound from ChatScreen via [CameraEngine.attach]; this field just holds
    // the singleton so the screen and ViewModel see the same instance.
    // @Volatile because cameraEngine() is called on Main (DisposableEffect)
    // and captureJpeg() runs on Dispatchers.IO inside sendAudioMessage.
    @Volatile private var cameraEngineInstance: CameraEngine? = null

    private var tts: TtsEngineApi? = null
    private var ttsReady = false

    // Owns the audio mode + speaker routing for the entire voice-mode
    // session (independent of mic-capture stop/restart cycles per turn).
    // Without this living above the per-turn lifecycle, the second
    // sentence onward in a TTS reply routes to the earpiece while the
    // mic-stop tears down the routing asynchronously.
    private val voiceAudioRouting = VoiceAudioRouting(getApplication())

    private val languageDetector = LanguageDetector()
    // BCP-47 tag for the language we believe the conversation is currently in.
    // Drives EXTRA_LANGUAGE on the next startListening() call. Updated whenever
    // ML Kit identifies a language on either a transcript or the model's reply.
    @Volatile private var currentLanguage: String = Locale.getDefault().toLanguageTag()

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

    /**
     * Track the user's most-recent in-flight download Job so it can be
     * cancelled from the UI. The same field covers Gemma + smart-turn +
     * encoder downloads since only one runs at a time (the EmptyState
     * Download button is hidden once the dialog's download starts and
     * vice versa).
     */
    private var downloadJob: Job? = null

    /**
     * Download the currently-selected LLM model from its
     * [ModelProfile.downloadUrl]. Resumes from any partial file. On
     * success, automatically calls [loadModel] so the user is dropped
     * straight into a usable chat.
     */
    fun downloadActiveModel() {
        val profile = _state.value.activeModel
        val url = profile.downloadUrl ?: run {
            _state.update {
                it.copy(activeDownload = ActiveDownload(
                    label = profile.displayName,
                    bytesRead = 0L,
                    totalBytes = null,
                    errorMessage = "No download URL configured for this model.",
                ))
            }
            return
        }
        val previous = downloadJob
        downloadJob = viewModelScope.launch {
            // cancelAndJoin so the previous job's `finally` block fully
            // releases (closes its connection, flushes the part file)
            // before we open a new one. Plain `cancel()` returns
            // immediately and would let two coroutines write to the
            // same .part file briefly under rapid double-tap.
            previous?.cancelAndJoin()
            val app = getApplication<Application>()
            val dest = java.io.File(app.getExternalFilesDir(null), profile.fileName)
            _state.update {
                it.copy(activeDownload = ActiveDownload(
                    label = profile.displayName,
                    bytesRead = 0L,
                    totalBytes = profile.approximateBytes.takeIf { b -> b > 0 },
                ))
            }
            val result = Downloader.download(url, dest) { read, total ->
                _state.update { ui ->
                    ui.copy(activeDownload = ui.activeDownload?.copy(
                        bytesRead = read,
                        totalBytes = total ?: ui.activeDownload.totalBytes,
                    ))
                }
            }
            when (result) {
                is Downloader.Result.Success -> {
                    _state.update { it.copy(activeDownload = null, error = null) }
                    loadModel()
                }
                is Downloader.Result.Cancelled -> {
                    _state.update { it.copy(activeDownload = null) }
                }
                is Downloader.Result.Failure -> {
                    _state.update { ui ->
                        ui.copy(activeDownload = ui.activeDownload?.copy(
                            errorMessage = result.reason,
                        ))
                    }
                }
            }
        }
    }

    /**
     * Download the smart-turn classifier ONNX (~8.7 MB) into the path
     * the engine expects. Caller (the optional-features dialog) is
     * responsible for hiding/disabling the download row when the file
     * already exists. The classifier picks up the new file on the next
     * voice-mode entry without an app restart.
     */
    fun downloadSmartTurn() {
        val previous = downloadJob
        downloadJob = viewModelScope.launch {
            previous?.cancelAndJoin()
            val app = getApplication<Application>()
            val dir = java.io.File(
                app.getExternalFilesDir(null),
                SmartTurnClassifier.DIR_NAME,
            ).also { it.mkdirs() }
            val dest = java.io.File(dir, SmartTurnClassifier.MODEL_FILE)
            // Re-download means the user wants fresh bytes even if the
            // file is already there. The default behavior of
            // [Downloader.download] is to no-op on already-present
            // files; force flag overrides that.
            val force = dest.exists() && dest.length() > 0
            _state.update {
                it.copy(activeDownload = ActiveDownload(
                    label = "Smart-turn classifier",
                    bytesRead = 0L,
                    totalBytes = SmartTurnClassifier.APPROXIMATE_BYTES,
                ))
            }
            val result = Downloader.download(
                url = SmartTurnClassifier.DOWNLOAD_URL,
                dest = dest,
                forceRedownload = force,
            ) { read, total ->
                _state.update { ui ->
                    ui.copy(activeDownload = ui.activeDownload?.copy(
                        bytesRead = read,
                        totalBytes = total ?: ui.activeDownload.totalBytes,
                    ))
                }
            }
            if (result is Downloader.Result.Success) {
                // Same-process pickup: reset the loadAttempted guard so
                // the engine reads the fresh file on the next voice-mode
                // entry. Without this, the user would have to kill the
                // app to benefit from the download.
                getApplication<VoiceAgentApp>().smartTurn.reload()
            }
            handleSecondaryDownloadResult(result)
        }
    }

    /**
     * Download the sentence encoder (~470 MB) + tokenizer.json (~17 MB)
     * for the optional semantic-memory retrieval path. Both files land
     * under `<filesDir>/embeddings/`. Dependent: tokenizer downloads
     * first so a partial-success leaves the smaller file in place.
     */
    fun downloadEncoder() {
        val previous = downloadJob
        downloadJob = viewModelScope.launch {
            previous?.cancelAndJoin()
            val app = getApplication<Application>()
            val dir = java.io.File(
                app.getExternalFilesDir(null),
                "embeddings",
            ).also { it.mkdirs() }
            val tokenizerFile = java.io.File(dir, "tokenizer.json")
            val modelFile = java.io.File(dir, "model.onnx")
            // Force flag for re-download (same logic as smart-turn).
            val forceTok = tokenizerFile.exists() && tokenizerFile.length() > 0
            val forceMdl = modelFile.exists() && modelFile.length() > 0
            _state.update {
                it.copy(activeDownload = ActiveDownload(
                    label = "Sentence encoder",
                    bytesRead = 0L,
                    totalBytes = ENCODER_TOKENIZER_BYTES + ENCODER_MODEL_BYTES,
                ))
            }
            // tokenizer.json (17 MB) first — small and fast.
            var result = Downloader.download(
                url = ENCODER_TOKENIZER_URL,
                dest = tokenizerFile,
                forceRedownload = forceTok,
            ) { read, _ ->
                _state.update { ui ->
                    ui.copy(activeDownload = ui.activeDownload?.copy(bytesRead = read))
                }
            }
            if (result !is Downloader.Result.Success) {
                handleSecondaryDownloadResult(result)
                return@launch
            }
            // model.onnx (470 MB) second.
            result = Downloader.download(
                url = ENCODER_MODEL_URL,
                dest = modelFile,
                forceRedownload = forceMdl,
            ) { read, _ ->
                _state.update { ui ->
                    ui.copy(activeDownload = ui.activeDownload?.copy(
                        bytesRead = ENCODER_TOKENIZER_BYTES + read,
                    ))
                }
            }
            if (result is Downloader.Result.Success) {
                // Same-process pickup: reset the encoder's loadAttempted
                // guard so semantic retrieval starts working without an
                // app restart. Best-effort backfill of any embedding-
                // less rows happens on the same coroutine afterwards.
                memory.reloadEncoder()
                memory.ensureEmbeddingsBackfilled()
            }
            handleSecondaryDownloadResult(result)
        }
    }

    /** Cancel any in-flight download and clear UI state. */
    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.update { it.copy(activeDownload = null) }
    }

    /**
     * Common terminal handler for downloads that don't trigger a
     * model reload (smart-turn, encoder). On success, just clear the
     * UI; on failure, keep the panel up with the error so the user
     * can retry.
     */
    private fun handleSecondaryDownloadResult(result: Downloader.Result) {
        when (result) {
            is Downloader.Result.Success ->
                _state.update { it.copy(activeDownload = null) }
            is Downloader.Result.Cancelled ->
                _state.update { it.copy(activeDownload = null) }
            is Downloader.Result.Failure ->
                _state.update { ui ->
                    ui.copy(activeDownload = ui.activeDownload?.copy(
                        errorMessage = result.reason,
                    ))
                }
        }
    }

    /** Detect whether the active connection is metered (cellular). */
    fun isOnMeteredNetwork(): Boolean {
        val cm = getApplication<Application>()
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        return cm?.isActiveNetworkMetered ?: false
    }

    /** True when smart-turn ONNX is on disk (the engine reads lazily). */
    fun smartTurnInstalled(): Boolean {
        val app = getApplication<Application>()
        return java.io.File(
            java.io.File(app.getExternalFilesDir(null), SmartTurnClassifier.DIR_NAME),
            SmartTurnClassifier.MODEL_FILE,
        ).exists()
    }

    /** True when the encoder ONNX + tokenizer are both on disk. */
    fun encoderInstalled(): Boolean {
        val app = getApplication<Application>()
        val dir = java.io.File(app.getExternalFilesDir(null), "embeddings")
        return java.io.File(dir, "model.onnx").exists() &&
            java.io.File(dir, "tokenizer.json").exists()
    }

    /**
     * Switch the active LLM. Persists the choice, closes the current engine,
     * updates [Models.current], and re-initializes against the new model file.
     * Clears chat messages + history because cross-model context isn't safe to
     * carry (different chat templates, different KV cache geometries).
     */
    fun switchModel(profile: ModelProfile) {
        if (profile.fileName == _state.value.activeModel.fileName) return

        // End the current session first so the in-flight episode gets summarized
        // by the *current* model before we tear it down.
        val sessionId = memory.currentSession()
        val historySnapshot = history.toList()
        history.clear()
        llm.resetConversation()

        val newPath = getApplication<Application>().getExternalFilesDir(null)?.absolutePath +
            "/${profile.fileName}"

        _state.update {
            it.copy(
                messages = emptyList(),
                isLoading = true,
                modelReady = false,
                error = null,
                modelPath = newPath,
                activeModel = profile,
            )
        }

        viewModelScope.launch {
            // Best-effort summarize-and-end with the OUTGOING model before switching.
            if (sessionId != null) {
                withContext(Dispatchers.IO) {
                    EpisodeSummarizer.summarizeAndPersist(llm, memory, sessionId, historySnapshot)
                    memory.endSession()
                }
            }

            try {
                if (!java.io.File(newPath).exists()) {
                    error("Model file not found: $newPath. Push it via `adb push <file>.litertlm /sdcard/Android/data/${getApplication<Application>().packageName}/files/`.")
                }
                withContext(Dispatchers.IO) {
                    llm.close()
                    Models.current = profile
                    llm.initialize(newPath)
                }
                persistActiveModel(profile)
                _state.update { it.copy(isLoading = false, modelReady = true) }
            } catch (e: Exception) {
                _state.update { it.copy(isLoading = false, error = e.message) }
            }
        }
    }

    private fun persistActiveModel(profile: ModelProfile) {
        getApplication<Application>()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_ACTIVE_MODEL, profile.fileName)
            .apply()
    }

    /**
     * Persist the user's TTS backend choice, voice ID, ElevenLabs
     * model, and ElevenLabs API key, then ask the routing engine to
     * reload. Lazy: backend / voice / model swaps take effect at the
     * next turn's first-sentence LID call. An API key transition
     * blank → set kicks off a background init via the router. Called
     * from the TTS settings dialog's Apply button.
     */
    fun applyTtsSettings(
        backend: String,
        voiceId: String,
        modelId: String,
        apiKey: String,
    ) {
        val app = getApplication<VoiceAgentApp>()
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_TTS_BACKEND, backend)
            .putString(PREF_ELEVENLABS_VOICE_ID, voiceId)
            .putString(PREF_ELEVENLABS_MODEL, modelId)
            .putString(PREF_ELEVENLABS_API_KEY, apiKey)
            .apply()
        app.tts.reload(app)
    }

    /** Snapshot of current TTS settings — used to seed the settings dialog. */
    fun currentTtsBackend(): String =
        getApplication<Application>()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREF_TTS_BACKEND, RoutingTtsEngine.BACKEND_ELEVENLABS)
            ?: RoutingTtsEngine.BACKEND_ELEVENLABS

    fun currentVoiceId(): String =
        getApplication<Application>()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREF_ELEVENLABS_VOICE_ID, ElevenLabsVoices.DEFAULT_VOICE_ID)
            ?: ElevenLabsVoices.DEFAULT_VOICE_ID

    fun currentModelId(): String =
        getApplication<Application>()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREF_ELEVENLABS_MODEL, ElevenLabsModels.DEFAULT_MODEL_ID)
            ?: ElevenLabsModels.DEFAULT_MODEL_ID

    /**
     * Snapshot of the user's currently-effective ElevenLabs API key.
     * Pref (entered in the dialog) takes precedence; falls back to
     * BuildConfig (developer's local.properties path) so existing
     * setups continue to work without forcing a re-entry.
     */
    fun currentApiKey(): String {
        val pref = getApplication<Application>()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREF_ELEVENLABS_API_KEY, "") ?: ""
        return if (pref.isNotBlank()) pref else BuildConfig.ELEVENLABS_API_KEY
    }

    fun isElevenLabsConfigured(): Boolean = currentApiKey().isNotBlank()

    fun clearMessages() {
        val sessionId = memory.currentSession()
        val historySnapshot = history.toList()
        history.clear()
        llm.resetConversation()
        _state.update { it.copy(messages = emptyList()) }

        // Best-effort summarize-and-end on chat clear. Runs on IO so the UI
        // returns to the empty state immediately; the summary just shows up
        // in the [Recent conversations] block of the next session.
        if (sessionId != null) {
            viewModelScope.launch(Dispatchers.IO) {
                EpisodeSummarizer.summarizeAndPersist(llm, memory, sessionId, historySnapshot)
                memory.endSession()
            }
        }
    }

    fun sendMessage(text: String) {
        if (text.isBlank() || !llm.isReady) return

        // Lazy session start on first message so users who open the app and
        // bounce don't leave empty episode rows. startSession is suspending
        // (mutex) but the call is cheap; runBlocking on Main is fine.
        if (memory.currentSession() == null) {
            runBlocking { memory.startSession() }
        }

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
            // Latency instrumentation: time from LLM stream start to first
            // tts.speak() call. Pairs with AudioTrackPlayer's
            // first_audio_write_ms to give a full per-turn breakdown.
            val streamStartMs = System.currentTimeMillis()
            var firstSpeakLogged = false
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
                            val sentences = SentenceExtractor.extractSentences(ttsSb)
                            if (sentences.isNotEmpty()) {
                                if (_state.value.voicePhase == VoicePhase.THINKING) {
                                    // First sentence available — detect the model's reply
                                    // language and align TTS before queuing speech. Also
                                    // update currentLanguage so the next mic open
                                    // matches even if the user switched languages.
                                    languageDetector.detect(sentences.first())?.let { tag ->
                                        tts?.setLanguageTag(tag)
                                        currentLanguage = tag
                                    }
                                    _state.update { it.copy(voicePhase = VoicePhase.SPEAKING) }
                                }
                                sentences.forEach { tts?.speak(it, isLast = false) }
                                if (!firstSpeakLogged) {
                                    firstSpeakLogged = true
                                    Log.d(TAG, "first_speak_ms=${System.currentTimeMillis() - streamStartMs}")
                                }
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
                history.add(HistoryTurn(text, visibleSb.toString()))

                if (_state.value.voiceModeActive) {
                    // Empty string routes to onError; the engine routes both onDone
                    // and onError to the completion callback, so the state machine
                    // wouldn't hang — but " " keeps the semantics clean.
                    val tail = ttsSb.toString().trim()
                    // Safety net: if streaming never produced a sentence
                    // boundary (very short reply, or just one CJK clause
                    // without a terminator), LID + setLanguageTag never
                    // fired and TTS would speak with the previous locale.
                    // Detect now from the full reply before queuing the tail.
                    if (_state.value.voicePhase == VoicePhase.THINKING && tail.isNotEmpty()) {
                        languageDetector.detect(tail)?.let { tag ->
                            tts?.setLanguageTag(tag)
                            currentLanguage = tag
                        }
                    }
                    tts?.speak(if (tail.isEmpty()) " " else tail, isLast = true)
                    if (_state.value.voicePhase == VoicePhase.THINKING) {
                        enterSpeaking()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "sendMessage stream failed", e)
                _state.update { s ->
                    val updated = s.messages.toMutableList().also {
                        it[it.lastIndex] = assistantMsg.copy(text = "[Error: ${e.message}]")
                    }
                    s.copy(messages = updated)
                }
                if (_state.value.voiceModeActive) {
                    _state.update { it.copy(voicePhase = VoicePhase.LISTENING) }
                    startVoiceCapture()
                }
            }
            _state.update { it.copy(isLoading = false) }
        }
    }

    fun enterVoiceMode() {
        viewModelScope.launch {
            if (!ttsReady) {
                // Use the app-scoped TTS instance preloaded by VoiceAgentApp.
                // The Deferred suspends until the initial init finishes — if
                // it's already done (typical case after Gemma's slow load),
                // resumes immediately. If the user opens voice mode before
                // init finishes, they wait here once and the engine is
                // ready for every subsequent entry.
                val app = getApplication<VoiceAgentApp>()
                val engine = app.tts
                val ok = app.ttsInitJob.await()
                if (!ok) {
                    _state.update { it.copy(error = "TTS unavailable on this device") }
                    return@launch
                }
                // onDone fires on the TTS internal thread — bounce to Main before
                // re-arming the mic (state-flow updates are thread-safe but the
                // half-duplex sequencing is clearer when it lives on Main).
                engine.setOnDone {
                    viewModelScope.launch(Dispatchers.Main) { onSpeakingFinished() }
                }
                tts = engine
                ttsReady = true
            }
            // SpeechRecognizer (push-to-talk) and AudioRecord (voice mode) both
            // hold the mic exclusively. Stop the recognizer before opening
            // AudioRecord so the handoff is clean.
            speech.stopListening()
            // Acquire MODE_IN_COMMUNICATION + speaker routing for the
            // entire voice-mode session. Lives above the per-turn
            // capture lifecycle so TTS sentences after the first one
            // also play through the loud speaker, not the earpiece.
            voiceAudioRouting.acquire()
            _state.update {
                it.copy(voiceModeActive = true, voicePhase = VoicePhase.LISTENING)
            }
            startVoiceCapture()
        }
    }

    fun exitVoiceMode() {
        bargeInCandidateStartMs = -1L
        tts?.stop()
        audioCapture?.stop()
        // Cancel any in-flight turn so the agent.run flow unwinds cleanly
        // before we tear down voice state. Mirrors the barge-in path —
        // tell the SDK first so the native worker stops, then cancel the
        // Kotlin Job. Don't null inFlightTurn here for the same reason
        // handleSpeechStart doesn't — the Job-equality guard in
        // sendAudioMessage's finally needs the field to still point at
        // the cancelled turn so isLoading flips false on cleanup.
        llm.cancelInFlight()
        inFlightTurn?.cancel()
        speech.stopListening()
        // Detach (but don't release) the camera so the user can re-enter
        // voice mode without paying provider-init cost again. release() is
        // deferred to onCleared.
        cameraEngineInstance?.detach()
        // Restore the system audio mode + clear the forced speaker
        // routing so other apps don't inherit our IN_COMMUNICATION
        // state. Idempotent: a duplicate exitVoiceMode is a no-op.
        voiceAudioRouting.release()
        _state.update {
            it.copy(
                voiceModeActive = false,
                voicePhase = VoicePhase.IDLE,
                isRecording = false,
                partialTranscript = "",
                cameraActive = false,
            )
        }
    }

    /**
     * Toggle the camera on/off. Only meaningful while voice-conversation mode
     * is active; the UI hides the toggle otherwise. Bind/unbind lifecycle is
     * driven from ChatScreen via [CameraEngine.attach] / [CameraEngine.detach]
     * in a DisposableEffect keyed on [ChatUiState.cameraActive].
     */
    fun toggleCamera() {
        if (!_state.value.voiceModeActive) return
        _state.update { it.copy(cameraActive = !it.cameraActive) }
    }

    /**
     * Lazily construct the singleton CameraEngine. The Composable layer holds
     * the lifecycle and PreviewView, so this just hands them an instance.
     */
    fun cameraEngine(): CameraEngine =
        cameraEngineInstance ?: CameraEngine(getApplication()).also { cameraEngineInstance = it }

    /**
     * Flip between back and front camera. The CameraEngine remembers its
     * attach() inputs so this re-binds without UI involvement — the same
     * PreviewView swaps to the other camera's stream in place.
     */
    fun flipCamera() {
        if (!_state.value.cameraActive) return
        cameraEngineInstance?.flipCamera()
        _state.update { it.copy(cameraIsFront = cameraEngineInstance?.isFront() ?: false) }
    }

    /**
     * Null-safe detach for the Composable's `onDispose` path. Calling
     * [cameraEngine] from inside `onDispose` would lazily construct a new
     * dangling [CameraEngine] if the ViewModel had already been cleared
     * (config-change race) — this variant just no-ops in that case.
     */
    fun detachCameraIfBound() {
        cameraEngineInstance?.detach()
    }

    fun onCameraError(message: String) {
        Log.w(TAG, "Camera error: $message")
        _state.update { it.copy(cameraActive = false, error = "Camera error: $message") }
    }

    private fun onSpeakingFinished() {
        if (!_state.value.voiceModeActive) return
        _state.update { it.copy(voicePhase = VoicePhase.LISTENING) }
        // With BARGE_IN_DURING_SPEAKING the mic stayed open through TTS
        // and there's nothing to re-arm. Under the legacy half-duplex
        // path we still wait POST_TTS_SETTLING_MS for room echo / speaker
        // tail to fade before reopening — without the delay the Silero
        // VAD picks up residual reverb as user speech and fires a turn
        // with garbage audio (visible historically as a cascade of
        // "[unintelligible audio]" bubbles).
        if (BARGE_IN_DURING_SPEAKING) return
        viewModelScope.launch {
            delay(POST_TTS_SETTLING_MS)
            if (_state.value.voiceModeActive && _state.value.voicePhase == VoicePhase.LISTENING) {
                audioCapture?.start()
            }
        }
    }

    /**
     * Transition to SPEAKING. With [BARGE_IN_DURING_SPEAKING] enabled the
     * mic stays open through the assistant's reply so a sustained user
     * utterance can interrupt — see [handleSpeechStart]'s confirm-window
     * path for how false positives from residual TTS echo are filtered.
     * With the flag off the engine reverts to half-duplex: mic stops
     * here, restarts in [onSpeakingFinished] after a settling window.
     */
    private fun enterSpeaking() {
        if (_state.value.voicePhase != VoicePhase.SPEAKING) {
            if (!BARGE_IN_DURING_SPEAKING) audioCapture?.stop()
        }
        _state.update { it.copy(voicePhase = VoicePhase.SPEAKING) }
    }

    /**
     * Voice-conversation mode capture. Lazy-creates [AudioCaptureEngine] +
     * subscribes to its event flow once; subsequent calls just re-arm the
     * existing engine. Capture is **continuous** across the entire voice-
     * mode session: after a [Final] endpoint, we immediately re-arm so a
     * subsequent [SpeechStart] can be detected while the agent is still
     * THINKING or SPEAKING — that's how barge-in works.
     */
    private fun startVoiceCapture() {
        if (!audioCaptureReady) {
            val engine = AudioCaptureEngine(getApplication())
            audioCapture = engine
            audioCaptureReady = true
            viewModelScope.launch {
                engine.events.collect { event ->
                    when (event) {
                        is AudioCaptureEngine.AudioCaptureEvent.Started ->
                            _state.update { it.copy(isRecording = true, partialTranscript = "") }
                        is AudioCaptureEngine.AudioCaptureEvent.SpeechStart ->
                            handleSpeechStart()
                        is AudioCaptureEngine.AudioCaptureEvent.Final -> {
                            // Final events that fire while we're still SPEAKING
                            // are *short-utterance candidates* — the user spoke
                            // briefly and stopped before the sustained-voicing
                            // fast-path could fire. Could be a backchannel
                            // ("uh-huh") or a brief interrupt ("stop"); we
                            // can't tell from timing alone. Hand the PCM to
                            // smart-turn for semantic classification.
                            // Under half-duplex (BARGE_IN_DURING_SPEAKING=false)
                            // the mic was stopped in enterSpeaking and Final
                            // can't fire here; this branch is unreachable then.
                            if (_state.value.voicePhase == VoicePhase.SPEAKING) {
                                bargeInCandidateStartMs = -1L
                                Log.d(TAG, "Final during SPEAKING (${event.pcm.size} bytes); classifying")
                                viewModelScope.launch { classifyAndMaybeBargeIn(event.pcm) }
                            } else {
                                _state.update { it.copy(isRecording = false) }
                                Log.d(TAG, "captured pcm bytes=${event.pcm.size}")
                                // Capture loop is continuous — it auto-resets
                                // per-utterance state after Final and keeps
                                // reading, so a barge-in SpeechStart during
                                // the next THINKING/SPEAKING is detectable
                                // without an explicit re-arm here.
                                if (event.pcm.isNotEmpty()) sendAudioMessage(event.pcm)
                            }
                        }
                        is AudioCaptureEngine.AudioCaptureEvent.Error -> {
                            Log.w(TAG, "Capture error: ${event.message}")
                            _state.update {
                                it.copy(
                                    isRecording = false,
                                    error = "Voice capture error: ${event.message}",
                                )
                            }
                            exitVoiceMode()
                        }
                    }
                }
            }
        }
        audioCapture?.start()
    }

    /**
     * VAD detected speech-onset. During LISTENING this is just the start of
     * a normal turn — the existing Final-event flow handles it, no action
     * here. During THINKING or SPEAKING this is **barge-in**: the user is
     * cutting in over the assistant. Halt TTS, cancel the in-flight agent
     * coroutine, and flip back to LISTENING. The capture loop continues
     * collecting the interrupting utterance and will fire its own Final
     * event when the user finishes — which the standard Final handler
     * picks up as the next turn.
     */
    private fun handleSpeechStart() {
        when (val phase = _state.value.voicePhase) {
            VoicePhase.THINKING -> {
                // Pre-TTS: the mic has been clean (no playback) so the VAD
                // signal is already trustworthy. Cancel immediately, no
                // confirm window — keeps THINKING-phase barge-in latency
                // at the VAD's internal 250 ms speech-debounce floor.
                executeBargeIn(phase)
            }
            VoicePhase.SPEAKING -> {
                // Mid-TTS: backchannels (uh-huh, yeah) and brief interrupts
                // ("stop") have nearly identical temporal profiles, so we
                // don't act on SpeechStart alone — the actual decision is
                // made when Final fires (smart-turn classifies the captured
                // PCM) or when this fast-path timer trips first.
                //
                // Sustained-voicing fast-path: the user is committing to a
                // long utterance (>= INTERRUPT_HOLD_MS continuous voicing
                // with no endpoint). That's not a backchannel — fire
                // barge-in directly without waiting for the classifier.
                if (!BARGE_IN_DURING_SPEAKING) return
                val startMs = System.currentTimeMillis()
                bargeInCandidateStartMs = startMs
                Log.d(TAG, "Barge-in candidate during SPEAKING; will fire if voicing sustains $INTERRUPT_HOLD_MS ms")
                viewModelScope.launch {
                    delay(INTERRUPT_HOLD_MS)
                    if (bargeInCandidateStartMs == startMs &&
                        _state.value.voicePhase == VoicePhase.SPEAKING &&
                        audioCapture?.isCurrentlySpeechActive() == true
                    ) {
                        Log.d(TAG, "Sustained-voicing fast-path: barge-in")
                        executeBargeIn(VoicePhase.SPEAKING)
                    }
                }
            }
            else -> Unit  // LISTENING / IDLE: SpeechStart is just normal speech onset
        }
    }

    /**
     * Cancel the in-flight assistant turn and flip back to LISTENING.
     * Called from both the immediate THINKING-phase path and the
     * confirm-windowed SPEAKING-phase path of [handleSpeechStart]. The
     * UI fixup (USER placeholder → VOICE_FALLBACK if pass 1 hadn't
     * fired yet) is the same in both cases — the placeholder lookup
     * naturally no-ops during SPEAKING since the transcript has
     * already filled in the bubble by then.
     */
    private fun executeBargeIn(fromPhase: VoicePhase) {
        Log.d(TAG, "Barge-in confirmed from $fromPhase")
        bargeInCandidateStartMs = -1L
        tts?.stop()                  // sets suppressOnDone, halts speech, clears queue
        // Abort the SDK's native sendMessageAsync FIRST. Without this, the
        // native worker thread keeps prefilling tokens after we cancel the
        // Kotlin Job — and the next turn's newConversation() close+create
        // races the still-running native side, SIGSEGV-ing inside
        // liblitertlm_jni.so. cancelProcess returns immediately; the
        // worker winds down on its own.
        llm.cancelInFlight()
        inFlightTurn?.cancel()       // throws CancellationException up the agent.run flow
        // Don't null inFlightTurn here. The cancelled coroutine's finally
        // block uses `coroutineContext[Job] === inFlightTurn` to tell
        // "this turn is still the active one" (and so should clear
        // isLoading) from "this turn was superseded by a new one" (skip
        // the clear, the new turn owns isLoading). Nulling here would
        // make the guard always evaluate false and leave isLoading stuck
        // at true after a barge-in. Re-cancelling an already-cancelled
        // Job from a later exitVoiceMode is a no-op.
        _state.update { s ->
            // Replace the placeholder USER bubble (still showing
            // VOICE_PLACEHOLDER because the cancelled turn never reached
            // its onTranscript callback) with VOICE_FALLBACK so the chat
            // history isn't a permanent eyesore. Keep the half-emitted
            // ASSISTANT bubble text as-is — user can see what got cut off.
            val msgs = s.messages.toMutableList()
            val userIdx = msgs.indexOfLast {
                it.role == Message.Role.USER && it.text == VOICE_PLACEHOLDER
            }
            if (userIdx >= 0) msgs[userIdx] = msgs[userIdx].copy(text = VOICE_FALLBACK)
            s.copy(
                messages = msgs,
                voicePhase = VoicePhase.LISTENING,
            )
        }
    }

    /**
     * Classify a SPEAKING-phase short utterance via the smart-turn
     * on-device model and either fire barge-in (interrupt) or drop
     * (backchannel). Runs on a background coroutine off the events
     * collector — the assistant's reply keeps streaming while the
     * classifier runs (~50–100 ms preprocessing + ~10 ms inference on
     * Snapdragon).
     *
     * Fail-open: if the smart-turn model file isn't present on the
     * device, [SmartTurnClassifier.classifyTurnCompletion] returns null
     * and we treat the clip as a backchannel (drop). Real interrupts
     * still work via the sustained-voicing fast-path in
     * [handleSpeechStart] when the user voices for INTERRUPT_HOLD_MS+.
     */
    private suspend fun classifyAndMaybeBargeIn(pcm: ByteArray) {
        val classifier = getApplication<VoiceAgentApp>().smartTurn
        val score = classifier.classifyTurnCompletion(pcm)
        if (score == null) {
            Log.w(TAG, "smart-turn unavailable; dropping SPEAKING-phase Final as backchannel")
            return
        }
        if (score <= BACKCHANNEL_THRESHOLD) {
            Log.d(TAG, "smart-turn=$score → backchannel; drop")
            return
        }
        // Race guard: by the time classification completes the assistant
        // may have finished speaking on its own (onSpeakingFinished fired,
        // phase=LISTENING). In that case there's nothing to interrupt;
        // drop the clip — if the user wanted it as a fresh turn, they'll
        // re-speak after seeing the assistant finish naturally.
        if (_state.value.voicePhase != VoicePhase.SPEAKING) {
            Log.d(TAG, "smart-turn=$score but phase=${_state.value.voicePhase}; not in SPEAKING anymore, drop")
            return
        }
        Log.d(TAG, "smart-turn=$score → interrupt; barge-in + new turn")
        executeBargeIn(VoicePhase.SPEAKING)
        // Phase is now LISTENING; submit the captured PCM as the next turn
        // so the user's interrupt actually gets answered.
        sendAudioMessage(pcm)
    }

    /**
     * Audio-input turn. The user-side bubble starts as a placeholder and is
     * replaced by Gemma's pass-1 transcription via the [AgentEngine.run] audio
     * overload's [onTranscript] callback. Streamed assistant tokens are held
     * out of TTS until the transcript callback fires (or a 500 ms grace
     * period elapses) to minimize the UI race where TTS starts speaking
     * before the user can see what they said.
     */
    private fun sendAudioMessage(audioBytes: ByteArray) {
        if (!llm.isReady) return
        if (memory.currentSession() == null) {
            runBlocking { memory.startSession() }
        }

        val userMsg = Message(role = Message.Role.USER, text = VOICE_PLACEHOLDER)
        val assistantMsg = Message(role = Message.Role.ASSISTANT, text = "")
        _state.update {
            it.copy(
                messages = it.messages + userMsg + assistantMsg,
                isLoading = true,
                voicePhase = VoicePhase.THINKING,
            )
        }

        val capturedTranscript = AtomicReference<String?>(null)
        // Holds the JPEG captured by burst-pick so the success path can
        // append it to history (enables "what about that part?" follow-ups
        // without re-pointing the camera). AtomicReference because the
        // assignment happens on Dispatchers.IO and the read happens on
        // Main after withContext returns.
        val capturedImage = AtomicReference<ByteArray?>(null)
        val streamStartMs = System.currentTimeMillis()
        // Snapshot cameraActive once at endpoint. Holding off the capture
        // until inside the IO coroutine keeps the call site declarative; if
        // the user toggles the camera off mid-turn the captured frame is
        // still relevant to the question they just asked.
        val cameraOn = _state.value.cameraActive

        inFlightTurn = viewModelScope.launch {
            val visibleSb = StringBuilder()
            val ttsSb = StringBuilder()
            var ttsUnlocked = false
            // Latency instrumentation: time from voice-stream start (audio
            // input handed to the agent) to first tts.speak() call. Pairs
            // with AudioTrackPlayer's first_audio_write_ms log.
            var firstSpeakLogged = false
            try {
                withContext(Dispatchers.IO) {
                    // Burst-pick the sharpest of N=2 frames when the camera
                    // is on. A single shot can land mid-shake (especially
                    // with hand-held framing); cheap to take a second frame
                    // and pick the higher-Laplacian-variance one.
                    val image = if (cameraOn) cameraEngineInstance?.captureBest() else null
                    capturedImage.set(image)
                    if (cameraOn) Log.d(TAG, "vision: captured ${image?.size ?: 0} jpeg bytes")
                    agent.run(audioBytes, image, history.toList()) { transcript ->
                        Log.d(TAG, "transcript: '${transcript.take(80)}'")
                        capturedTranscript.set(transcript)
                        // Tool callbacks fire on a worker thread.
                        // MutableStateFlow.update is thread-safe; the message
                        // list is replaced atomically.
                        _state.update { s ->
                            val msgs = s.messages.toMutableList()
                            // USER bubble is the second-to-last entry we just
                            // inserted (ASSISTANT is at lastIndex). Find by
                            // role + placeholder match to avoid nudging an
                            // older bubble if the user clears mid-turn.
                            val userIdx = msgs.indexOfLast {
                                it.role == Message.Role.USER && it.text == VOICE_PLACEHOLDER
                            }
                            if (userIdx >= 0) {
                                msgs[userIdx] = msgs[userIdx].copy(text = transcript)
                            }
                            s.copy(messages = msgs)
                        }
                    }.collect { token ->
                        visibleSb.append(token)
                        if (_state.value.voiceModeActive) {
                            ttsSb.append(token)
                            if (!ttsUnlocked) {
                                ttsUnlocked = capturedTranscript.get() != null ||
                                    (System.currentTimeMillis() - streamStartMs > TTS_GATE_MS)
                            }
                            if (ttsUnlocked) {
                                val sentences = SentenceExtractor.extractSentences(ttsSb)
                                if (sentences.isNotEmpty()) {
                                    if (_state.value.voicePhase == VoicePhase.THINKING) {
                                        languageDetector.detect(sentences.first())?.let { tag ->
                                            tts?.setLanguageTag(tag)
                                            currentLanguage = tag
                                        }
                                        enterSpeaking()
                                    }
                                    // Re-check phase after the optional THINKING→SPEAKING
                                    // transition above. If a concurrent barge-in flipped us
                                    // back to LISTENING (executeBargeIn fired between
                                    // sentence-extraction and here), drop these sentences
                                    // — speaking after tts.stop() would queue ghost audio.
                                    if (_state.value.voicePhase == VoicePhase.SPEAKING) {
                                        sentences.forEach { tts?.speak(it, isLast = false) }
                                        if (!firstSpeakLogged) {
                                            firstSpeakLogged = true
                                            Log.d(TAG, "first_speak_ms=${System.currentTimeMillis() - streamStartMs}")
                                        }
                                    }
                                }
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

                Log.d(TAG, "stream done. visibleLen=${visibleSb.length}")
                // AgentEngine.run(audio) guarantees onTranscript fires before
                // the reply pass starts (with "[unintelligible audio]" if the
                // transcribe stream produced nothing), so capturedTranscript
                // is non-null on the success path. Image is null when the
                // camera was off or capture failed; either way the next
                // turn's history will reflect what actually happened.
                history.add(HistoryTurn(
                    user = capturedTranscript.get() ?: VOICE_FALLBACK,
                    assistant = visibleSb.toString(),
                    image = capturedImage.get(),
                ))

                if (_state.value.voiceModeActive) {
                    val tail = ttsSb.toString().trim()
                    // Safety net: if streaming never produced a sentence
                    // boundary (very short reply, or just one CJK clause
                    // without a terminator), LID + setLanguageTag never
                    // fired and TTS would speak with the previous locale.
                    // Detect now from the full reply before queuing the tail.
                    if (_state.value.voicePhase == VoicePhase.THINKING && tail.isNotEmpty()) {
                        languageDetector.detect(tail)?.let { tag ->
                            tts?.setLanguageTag(tag)
                            currentLanguage = tag
                        }
                    }
                    // Drop the tail if a barge-in already cancelled this turn:
                    // phase would be LISTENING, and queuing another speak()
                    // after tts.stop() would resurrect playback past the cut.
                    if (_state.value.voicePhase != VoicePhase.LISTENING) {
                        tts?.speak(if (tail.isEmpty()) " " else tail, isLast = true)
                        if (_state.value.voicePhase == VoicePhase.THINKING) {
                            enterSpeaking()
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Barge-in path. handleSpeechStart already fixed up the UI
                // state (placeholder USER bubble → fallback, phase → LISTENING),
                // so don't overwrite the assistant bubble — let the user see
                // whatever streamed before the interrupt.
                Log.d(TAG, "Turn cancelled (barge-in)")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "sendAudioMessage stream failed", e)
                _state.update { s ->
                    val msgs = s.messages.toMutableList()
                    // If the transcribe pass failed before onTranscript fired,
                    // the USER bubble is still the placeholder glyph — collapse
                    // it so the chat thread isn't permanently confusing.
                    val userIdx = msgs.indexOfLast {
                        it.role == Message.Role.USER && it.text == VOICE_PLACEHOLDER
                    }
                    if (userIdx >= 0) msgs[userIdx] = msgs[userIdx].copy(text = VOICE_FALLBACK)
                    msgs[msgs.lastIndex] = assistantMsg.copy(text = "[Error: ${e.message}]")
                    s.copy(messages = msgs)
                }
                if (_state.value.voiceModeActive) {
                    _state.update { it.copy(voicePhase = VoicePhase.LISTENING) }
                    // Capture is continuous now — no manual re-arm needed.
                }
            } finally {
                // Only flip isLoading if this is still the active turn.
                // Barge-in cancels this coroutine and starts a new turn,
                // which has already set isLoading = true; if we updated
                // unconditionally, our finally (running after the new
                // turn's setup) would clobber that. Compare Jobs to tell
                // "us" from "the next turn".
                if (coroutineContext[Job] === inFlightTurn) {
                    _state.update { it.copy(isLoading = false) }
                }
            }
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
                                if (transcript.isNotBlank()) {
                                    // Run LID off the transcript so the *next* mic open
                                    // uses the right EXTRA_LANGUAGE. Doesn't block sendMessage.
                                    viewModelScope.launch {
                                        languageDetector.detect(transcript)?.let { currentLanguage = it }
                                    }
                                    sendMessage(transcript)
                                }
                            }
                            is SpeechEngine.SpeechEvent.Error -> {
                                _state.update { it.copy(isRecording = false, partialTranscript = "") }
                                // startRecording() is only invoked from push-to-talk
                                // text mode now; voice-conversation mode runs through
                                // AudioCaptureEngine and never enters this branch.
                            }
                        }
                    }
                }
            }
            speech.startListening(currentLanguage)
            _state.update { it.copy(isRecording = true, partialTranscript = "") }
        }
    }

    fun stopRecording() {
        speech.stopListening()
        _state.update { it.copy(isRecording = false, partialTranscript = "") }
    }

    override fun onCleared() {
        // Mark the open session ended (no summarization on app teardown — llm
        // is closing below, and we don't have a long-lived scope to await a
        // summarization call. The episode row keeps endedAt=null which
        // recentEpisodes() filters out, so it won't pollute future retrieval.
        runBlocking { memory.endSession() }
        languageDetector.close()
        // NOTE: do NOT shut down [tts] here. It's the app-scoped
        // RoutingTtsEngine owned by VoiceAgentApp and outlives any
        // individual ViewModel — calling shutdown() at onCleared would
        // permanently disable TTS for any subsequent ViewModel (e.g.
        // after a configuration-change recreation).
        // Belt-and-braces: ensure audio routing is restored even if
        // the activity is killed without an exitVoiceMode pass.
        voiceAudioRouting.release()
        speech.destroy()
        audioCapture?.release()
        cameraEngineInstance?.release()
        llm.close()
    }
}
