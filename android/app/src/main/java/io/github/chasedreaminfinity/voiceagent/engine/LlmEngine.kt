package io.github.chasedreaminfinity.voiceagent.engine

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import io.github.chasedreaminfinity.voiceagent.engine.profiling.ProfileContext
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

open class LlmEngine(
    private val context: Context?,
) {
    // Read the active profile lazily on every access. ChatViewModel.switchModel
    // updates Models.current and then calls close()+initialize(); the engine
    // picks up the new profile without needing re-injection.
    private val model: ModelProfile get() = Models.current


    private var engine: Engine? = null
    // @Volatile because cancelInFlight() reads from Main while
    // newConversation() writes from the IO dispatcher used by sendMessageAsync.
    // Kotlin coroutines' dispatcher hop usually provides happens-before, but
    // making the safe-publication contract explicit costs nothing at runtime
    // and stops the compiler from being clever about caching the field.
    @Volatile private var conversation: Conversation? = null

    open val isReady: Boolean get() = engine != null

    /**
     * Tracks whether *any* generateStream call has produced its first
     * complete on this engine instance. Profiler.memSnapshot fires
     * once for `model.firstInferenceComplete` when this flips.
     */
    private val firstInferenceLogged = AtomicBoolean(false)

    open fun initialize(modelPath: String) {
        Profiler.latency("llm.initialize") {
            initializeInner(modelPath)
        }
        // Profiler anchor #2 of seven: resident set right after the
        // mmap + GPU-shader-compile lands. Snapshot is dispatched on
        // the app-scoped IO supervisor; memSnapshot itself hops to
        // Default before reading Debug.getMemoryInfo.
        ProfileContext.appScope?.launch { Profiler.memSnapshot("model.loaded") }
    }

    private fun initializeInner(modelPath: String) {
        engine?.close()
        firstInferenceLogged.set(false)
        // Backend.GPU() = OpenCL path via Qualcomm's libOpenCL.so (granted by
        // <uses-native-library> in the manifest). Backend.GpuArtisan (Vulkan/WebGPU)
        // is rejected for the per_layer_embedder architecture used by Gemma 4.
        // Backend.NPU requires libLiteRtRuntimeDispatch_QnnHtp.so which isn't shipped
        // in the AAR. CPU is blocked by a LiteRT-LM 0.10.2 DYNAMIC_UPDATE_SLICE bug.
        // maxNumTokens comes from the active ModelProfile (4000 for both Gemma 4
        // E2B and E4B, matching their KV budget; too-small values cause tensor
        // allocation failures on prefill). cacheDir=null for external storage paths.
        //
        // audioBackend = CPU: Gemma 4's audio encoder is a small Conformer-class
        // model; running it on CPU avoids another OpenCL shader-compile pass and
        // sidesteps the trunk-vs-encoder GPU-memory-share question. Setting this
        // explicitly is required — leaving it at the SDK default crashes the
        // engine worker with SIGSEGV at audio prefill (null deref in liblitertlm_jni).
        //
        // visionBackend = CPU + maxNumImages = 1: the vision encoder
        // (MobileNetV5-class for Gemma 4) has the same explicit-backend
        // requirement as audio; sending an Image content with the SDK
        // default backend SIGSEGVs at vision prefill in liblitertlm_jni
        // (Thread-17, null deref). maxNumImages stays at 1 — the SDK
        // appears to enforce an EXACT image count per prompt rather
        // than a maximum, so bumping it to 2 caused INVALID_ARGUMENT
        // ("Provided less images than expected in the prompt") on any
        // turn that didn't carry exactly that many images. Multi-image
        // conversation is parked behind that SDK behaviour. The other
        // half of the rendezvous is `AgentEngine.MAX_PRIOR_IMAGES = 0`,
        // which strips history images upstream so the count stays at
        // exactly "current image only" or "no images" — bumping either
        // constant requires resolving the SDK's exact-count contract
        // first; both should move together.
        engine = Engine(
            EngineConfig(modelPath = modelPath, backend = Backend.GPU(),
                visionBackend = Backend.CPU(),
                audioBackend = Backend.CPU(),
                maxNumTokens = model.maxTokens,
                maxNumImages = 1,
                cacheDir = null)
        ).also { it.initialize() }
    }

    /**
     * Streams text tokens for [userInput], with optional [history], optional
     * [systemInstruction], and optional [tools].
     *
     * Each call resets the underlying Conversation, then re-creates it with
     * `automaticToolCalling = true` so the LiteRT-LM SDK invokes registered
     * `@Tool` methods natively (no app-side scanning of `<tool_call>` text).
     * History is fed as structured `initialMessages`, not concatenated into
     * the prompt — the model's chat template (turn delimiters, tool-call
     * wire format) lives inside the `.litertlm` weights and is applied by
     * the SDK internally.
     */
    open fun generateStream(
        userInput: String,
        history: List<HistoryTurn> = emptyList(),
        systemInstruction: String? = null,
        tools: List<ToolProvider> = emptyList(),
    ): Flow<String> {
        val conv = newConversation(history, systemInstruction, tools)
        return conv.sendMessageAsync(userInput).map { it.visibleText() }
            .instrumentLlm("text")
    }

    /**
     * Audio-input overload: streams tokens in response to raw 16-bit LE mono
     * 16 kHz PCM ([audioBytes], no WAV header) captured by AudioCaptureEngine.
     *
     * The SDK feeds [Content.AudioBytes] through `miniaudio` for decoding,
     * which expects a container format it can sniff (WAV/OGG/MP3/FLAC) — not
     * raw PCM. We wrap the PCM in a 44-byte WAV (RIFF) header here so
     * AudioCaptureEngine can stay format-agnostic. Tools are dispatched the
     * same way as in the text overload.
     */
    open fun generateStream(
        audioBytes: ByteArray,
        history: List<HistoryTurn> = emptyList(),
        systemInstruction: String? = null,
        tools: List<ToolProvider> = emptyList(),
    ): Flow<String> {
        val conv = newConversation(history, systemInstruction, tools)
        val wav = pcm16ToWav(audioBytes, sampleRate = 16000, channels = 1)
        return conv.sendMessageAsync(Contents.of(Content.AudioBytes(wav)))
            .map { it.visibleText() }
            .instrumentLlm("audio")
    }

    /**
     * Image+text overload used by voice-conversation mode's vision channel.
     * [imageJpeg] is a self-describing JPEG (orientation already corrected
     * upstream — the SDK's `Content.ImageBytes` carries no rotation field);
     * [userInput] is the text question the model should answer about the
     * image. Tool dispatch + history work the same as the text-only path.
     *
     * Both contents are passed in a single `sendMessageAsync` so Gemma sees
     * the image alongside the prompt in one prefill — no two-step "show then
     * ask" handshake.
     */
    open fun generateStream(
        userInput: String,
        imageJpeg: ByteArray,
        history: List<HistoryTurn> = emptyList(),
        systemInstruction: String? = null,
        tools: List<ToolProvider> = emptyList(),
    ): Flow<String> {
        val conv = newConversation(history, systemInstruction, tools)
        return conv.sendMessageAsync(
            Contents.of(Content.ImageBytes(imageJpeg), Content.Text(userInput))
        ).map { it.visibleText() }
            .instrumentLlm("imageText")
    }

    /**
     * Decorate a token Flow with the structured profiler events:
     *   - `llm.ttft.<tag>` on the first emitted token (time-to-first-token).
     *   - `llm.stream.done` on flow completion (overload, total tokens, total ms, tokens/sec).
     *   - One-shot `model.firstInferenceComplete` mem snapshot via [firstInferenceLogged].
     *
     * Counters live on the per-collect instance via `var` captures —
     * each collect of the returned Flow gets a fresh count, so a
     * cancelled-and-restarted turn doesn't bleed counts across.
     */
    private fun Flow<String>.instrumentLlm(tag: String): Flow<String> {
        val t0 = Profiler.nowNanos()
        var firstTokenSeen = false
        var tokenCount = 0
        return this
            .onEach {
                if (!firstTokenSeen) {
                    val ms = (Profiler.nowNanos() - t0) / 1_000_000
                    Profiler.event("llm.ttft.$tag", "ms=$ms")
                    firstTokenSeen = true
                }
                tokenCount++
            }
            .onCompletion { cause ->
                val ms = (Profiler.nowNanos() - t0) / 1_000_000
                val tps = if (ms > 0) tokenCount * 1000L / ms else 0L
                val outcome = when {
                    cause == null -> "ok"
                    cause is kotlinx.coroutines.CancellationException -> "cancelled"
                    else -> "error"
                }
                Profiler.event(
                    "llm.stream.done",
                    "overload=$tag tokens=$tokenCount ms=$ms tps=$tps outcome=$outcome",
                )
                if (cause == null && firstInferenceLogged.compareAndSet(false, true)) {
                    ProfileContext.appScope?.launch {
                        Profiler.memSnapshot("model.firstInferenceComplete")
                    }
                }
            }
    }

    companion object {
        /**
         * Wrap raw 16-bit signed LE PCM in a 44-byte WAV/RIFF header. Gemma 4's
         * audio modality is decoded via `miniaudio` inside the SDK, which sniffs
         * by container header — raw PCM produces "Failed to initialize miniaudio
         * decoder, error code: -10". WAV is the simplest container miniaudio
         * accepts; 44 bytes of overhead per utterance is negligible.
         *
         * `internal` so the unit test in the same Gradle module can verify the
         * header bytes; not part of any public API contract.
         */
        internal fun pcm16ToWav(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
            val bitsPerSample = 16
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val blockAlign = channels * bitsPerSample / 8
            val dataSize = pcm.size
            val out = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray(Charsets.US_ASCII))
            out.putInt(36 + dataSize)
            out.put("WAVE".toByteArray(Charsets.US_ASCII))
            out.put("fmt ".toByteArray(Charsets.US_ASCII))
            out.putInt(16)              // PCM fmt chunk size
            out.putShort(1)             // audioFormat = 1 (PCM)
            out.putShort(channels.toShort())
            out.putInt(sampleRate)
            out.putInt(byteRate)
            out.putShort(blockAlign.toShort())
            out.putShort(bitsPerSample.toShort())
            out.put("data".toByteArray(Charsets.US_ASCII))
            out.putInt(dataSize)
            out.put(pcm)
            return out.array()
        }
    }

    private fun newConversation(
        history: List<HistoryTurn>,
        systemInstruction: String?,
        tools: List<ToolProvider>,
    ): Conversation {
        val eng = checkNotNull(engine) { "LlmEngine.initialize() must be called first" }
        conversation?.close()
        return eng.createConversation(
            ConversationConfig(
                systemInstruction = systemInstruction?.let { Contents.of(it) },
                initialMessages = history.flatMap { turn ->
                    // When a past user turn carried an image, replay it in
                    // initialMessages so the model can refer back to it
                    // ("what about that other part?"). Conservative cap on
                    // how many history images survive is enforced upstream
                    // in AgentEngine (see capHistoryImages) — by the time
                    // we get here, only the cap-allowed images remain set.
                    val userContents = if (turn.image != null) {
                        Contents.of(Content.ImageBytes(turn.image), Content.Text(turn.user))
                    } else {
                        Contents.of(turn.user)
                    }
                    listOf(Message.user(userContents), Message.model(Contents.of(turn.assistant)))
                },
                tools = tools,
                automaticToolCalling = true,
                samplerConfig = SamplerConfig(
                    topK = model.sampler.topK,
                    topP = model.sampler.topP,
                    temperature = model.sampler.temperature,
                ),
            )
        ).also { conversation = it }
    }

    private fun Message.visibleText(): String = contents.contents
        .filterIsInstance<Content.Text>()
        .joinToString("") { it.text }

    fun resetConversation() {
        conversation?.close()
        conversation = null
    }

    /**
     * Abort the in-flight native sendMessageAsync if any. Used by
     * ChatViewModel's barge-in handler so the SDK's native worker stops
     * promptly instead of running to completion on its own thread — which
     * would race with the next turn's `newConversation()` close+create
     * and SIGSEGV inside `liblitertlm_jni.so`. Safe to call when nothing
     * is in flight; the SDK's `cancelProcess()` is idempotent.
     */
    fun cancelInFlight() {
        Profiler.event("llm.cancel")
        try { conversation?.cancelProcess() } catch (_: Exception) {}
    }

    fun close() {
        conversation?.close()
        conversation = null
        engine?.close()
        engine = null
    }
}
