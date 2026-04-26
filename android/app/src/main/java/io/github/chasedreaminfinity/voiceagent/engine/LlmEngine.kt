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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

open class LlmEngine(
    private val context: Context?,
    private val model: ModelProfile = Models.current,
) {

    private var engine: Engine? = null
    private var conversation: Conversation? = null

    open val isReady: Boolean get() = engine != null

    open fun initialize(modelPath: String) {
        engine?.close()
        // Backend.GPU() = OpenCL path via Qualcomm's libOpenCL.so (granted by
        // <uses-native-library> in the manifest). Backend.GpuArtisan (Vulkan/WebGPU)
        // is rejected for the per_layer_embedder architecture used by Gemma 4 E2B.
        // Backend.NPU requires libLiteRtRuntimeDispatch_QnnHtp.so which isn't shipped
        // in the AAR. CPU is blocked by a LiteRT-LM 0.10.2 DYNAMIC_UPDATE_SLICE bug.
        // maxNumTokens comes from the active ModelProfile (e.g. 4000 for Gemma 4 E2B,
        // matches its KV budget; too-small values cause tensor allocation failures on
        // prefill). cacheDir=null for external storage paths.
        engine = Engine(
            EngineConfig(modelPath = modelPath, backend = Backend.GPU(),
                maxNumTokens = model.maxTokens, cacheDir = null)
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
        history: List<Pair<String, String>> = emptyList(),
        systemInstruction: String? = null,
        tools: List<ToolProvider> = emptyList(),
    ): Flow<String> {
        val eng = checkNotNull(engine) { "LlmEngine.initialize() must be called first" }
        conversation?.close()
        conversation = eng.createConversation(
            ConversationConfig(
                systemInstruction = systemInstruction?.let { Contents.of(it) },
                initialMessages = history.flatMap { (u, a) ->
                    listOf(Message.user(u), Message.model(Contents.of(a)))
                },
                tools = tools,
                automaticToolCalling = true,
                samplerConfig = SamplerConfig(
                    topK = model.sampler.topK,
                    topP = model.sampler.topP,
                    temperature = model.sampler.temperature,
                ),
            )
        )
        return conversation!!.sendMessageAsync(userInput).map { msg ->
            msg.contents.contents
                .filterIsInstance<Content.Text>()
                .joinToString("") { it.text }
        }
    }

    fun resetConversation() {
        conversation?.close()
        conversation = null
    }

    fun close() {
        conversation?.close()
        conversation = null
        engine?.close()
        engine = null
    }
}
