package io.github.chasedreaminfinity.voiceagent.engine

import com.google.ai.edge.litertlm.ToolSet
import com.google.ai.edge.litertlm.tool
import kotlinx.coroutines.flow.Flow

/**
 * Thin orchestrator over [LlmEngine]. Owns the assistant's system instruction
 * and the registered tool set; delegates streaming + native tool dispatch to
 * the LiteRT-LM SDK via `ConversationConfig.tools` and `automaticToolCalling`.
 *
 * Tools are declared as `@Tool`-annotated methods on a class implementing
 * [ToolSet] (see `tools/BuiltinTools.kt`). The SDK detects tool calls in the
 * model's output, invokes the matching method, and feeds the result back as
 * `Content.ToolResponse` for continuation — no app-side text scanning.
 */
class AgentEngine(
    private val llm: LlmEngine,
    toolSet: ToolSet,
    private val model: ModelProfile = Models.current,
) {
    private val toolProviders = listOf(tool(toolSet))

    /**
     * Runs one agent turn. Returns a Flow of visible text tokens; tool calls
     * are dispatched silently inside the SDK. Completes when the model
     * finishes its final response.
     */
    fun run(
        userInput: String,
        history: List<Pair<String, String>> = emptyList(),
    ): Flow<String> = llm.generateStream(
        userInput = userInput,
        history = history,
        systemInstruction = SYSTEM_INSTRUCTION,
        tools = toolProviders,
    )

    companion object {
        private const val SYSTEM_INSTRUCTION =
            "You are a helpful voice assistant. Keep responses concise — they will be spoken aloud."
    }
}
