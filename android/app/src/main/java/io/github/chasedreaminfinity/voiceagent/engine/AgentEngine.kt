package io.github.chasedreaminfinity.voiceagent.engine

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class Tool(
    val name: String,
    val description: String,
    val parametersSchema: String, // JSON Schema string
    val handler: suspend (JsonObject) -> String,
)

/**
 * Kotlin-native agent loop inspired by OpenAI Agents SDK and Hermes tool-calling.
 *
 * Model-specific concerns (chat-template structure, tool-call delimiters) live
 * in [ModelProfile.template]. This class only orchestrates the streaming +
 * tool-execution loop.
 *
 * Loop:
 *  1. Build SYSTEM block (lists registered tools + template-specific call instructions)
 *  2. Render full prompt via the template
 *  3. Stream tokens from LLM
 *  4. If tool-call open tag detected: pause stream, execute tool, append tool exchange,
 *     resume with a fresh generateStream call
 *  5. Emit visible (non-tool) tokens to the caller
 */
class AgentEngine(
    private val llm: LlmEngine,
    private val model: ModelProfile = Models.current,
) {

    private val tools = mutableMapOf<String, Tool>()

    fun registerTool(tool: Tool) {
        tools[tool.name] = tool
    }

    /**
     * Runs one agent turn. Returns a Flow of visible text tokens (tool calls
     * are executed silently). Completes when the model finishes its final response.
     */
    fun run(
        userInput: String,
        history: List<Pair<String, String>> = emptyList(), // (user, assistant) pairs
    ): Flow<String> = flow {
        val template = model.template
        val openTag = template.toolCallOpenTag
        val closeTag = template.toolCallCloseTag

        val prompt = template.render(buildSystemBlock(), history, userInput)
        val sb = StringBuilder()
        var inToolCall = false
        val toolCallBuf = StringBuilder()

        llm.generateStream(prompt).collect { token ->
            sb.append(token)

            // Detect the open tag once it has fully arrived (may span tokens — sb buffers it).
            val currentText = sb.toString()
            if (!inToolCall && currentText.contains(openTag)) {
                val before = currentText.substringBefore(openTag)
                if (before.isNotEmpty()) emit(before)
                sb.clear()
                sb.append(openTag)
                inToolCall = true
                toolCallBuf.clear()
            }

            if (inToolCall) {
                toolCallBuf.append(token)
                val callText = toolCallBuf.toString()
                if (callText.contains(closeTag)) {
                    val callJson = callText
                        .substringAfter(openTag)
                        .substringBefore(closeTag)
                        .trim()
                    val result = executeToolCall(callJson)
                    val visibleSoFar = sb.toString().substringBefore(openTag)
                    sb.clear()
                    inToolCall = false
                    toolCallBuf.clear()

                    val continuation = buildString {
                        append(prompt)
                        if (visibleSoFar.isNotEmpty()) append(visibleSoFar)
                        append(template.toolExchange(callJson, result))
                    }
                    llm.generateStream(continuation).collect { t -> emit(t) }
                }
            } else {
                emit(token)
            }
        }
    }

    private suspend fun executeToolCall(callJson: String): String {
        return try {
            val obj = Json.parseToJsonElement(callJson).jsonObject
            val name = obj["name"]?.jsonPrimitive?.content ?: return "error: missing tool name"
            val args = obj["arguments"]?.jsonObject ?: JsonObject(emptyMap())
            tools[name]?.handler?.invoke(args) ?: "error: unknown tool '$name'"
        } catch (e: Exception) {
            "error: ${e.message}"
        }
    }

    /**
     * Builds the SYSTEM block that gets handed to the template. The `[SYSTEM]`
     * markers are an app-level convention (not template-specific); the actual
     * tool-call syntax instructions come from [ChatTemplate.toolCallInstructions]
     * because the delimiters depend on what the model was trained on.
     */
    private fun buildSystemBlock(): String = buildString {
        append("[SYSTEM]\n")
        if (tools.isNotEmpty()) {
            append("You are a helpful voice assistant. Keep responses concise — they will be spoken aloud.\n\n")
            append("Available tools:\n")
            tools.values.forEach { tool ->
                append("- ${tool.name}: ${tool.description}\n")
                append("  Parameters: ${tool.parametersSchema}\n")
            }
            append("\n")
            append(model.template.toolCallInstructions)
            append("\n")
        } else {
            append("You are a helpful voice assistant. Keep responses concise.")
        }
        append("[/SYSTEM]\n\n")
    }
}
