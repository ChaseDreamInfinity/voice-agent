package io.github.chasedreaminfinity.voiceagent.engine

/**
 * Single point of truth for everything that's specific to the underlying LLM
 * weights — the file name on disk, the KV-cache budget, the sampler defaults,
 * and the chat template the model was trained on.
 *
 * **To switch the underlying model**, define a new [ModelProfile] (and a matching
 * [ChatTemplate] if the model uses a different prompt format), then change the
 * value of [Models.current]. No other file in the codebase should mention a model
 * by name — `AgentEngine`, `LlmEngine`, `ChatViewModel`, and `ChatScreen` all
 * read from `Models.current` so the swap is a one-line change.
 *
 * The model swap is intentionally **not user-facing**: end users don't pick the
 * model. It's a developer/release-engineering concern.
 */
data class ModelProfile(
    /** Human-readable label (used in dev logs and the on-screen "model not found" hint). */
    val displayName: String,
    /** Filename in `getExternalFilesDir(null)/` — what `adb push` lands at. */
    val fileName: String,
    /** Max KV-cache tokens the engine should allocate. Match the model's training budget. */
    val maxTokens: Int,
    /** Chat template the model was instruction-tuned with. */
    val template: ChatTemplate,
    /** Sampling defaults — usually fine to leave at the model's recommended values. */
    val sampler: SamplerProfile = SamplerProfile(),
)

data class SamplerProfile(
    val topK: Int = 40,
    val topP: Double = 0.95,
    val temperature: Double = 1.0,
)

/**
 * Encapsulates a model family's prompt format and tool-call markers. Different
 * instruction-tuned models use different chat templates (Gemma's `<start_of_turn>`,
 * Llama 3's `<|start_header_id|>`, ChatML's `<|im_start|>`, etc.) and different
 * tool-call conventions — that variation lives entirely behind this interface.
 */
interface ChatTemplate {
    /**
     * Render a full prompt: optional SYSTEM block, prior turns, current user input,
     * with the trailing assistant-turn opening so the model knows to generate.
     * The template decides where SYSTEM goes (Gemma: inside first user turn;
     * Llama 3: own dedicated turn; etc.).
     */
    fun render(
        systemBlock: String?,
        history: List<Pair<String, String>>,
        userInput: String,
    ): String

    /**
     * Format a tool_call + tool_result pair for re-injection into a continuation
     * prompt after a tool was executed mid-stream.
     */
    fun toolExchange(toolCallJson: String, toolResult: String): String

    /** Open delimiter the agent loop scans for to detect a tool call in the stream. */
    val toolCallOpenTag: String

    /** Close delimiter — together with [toolCallOpenTag] brackets the JSON payload. */
    val toolCallCloseTag: String

    /**
     * Instructions appended to the SYSTEM block telling the model how to emit
     * tool calls. Coupled to [toolCallOpenTag] / [toolCallCloseTag].
     */
    val toolCallInstructions: String
}

/**
 * Gemma 2 / 3 / 4 chat template. Structure:
 * ```
 * <bos>
 * <start_of_turn>user\n[SYSTEM]...[/SYSTEM]\n\n{user_1}<end_of_turn>\n
 * <start_of_turn>model\n{assistant_1}<end_of_turn>\n
 * <start_of_turn>user\n{user_2}<end_of_turn>\n
 * ...
 * <start_of_turn>model\n
 * ```
 * SYSTEM block is embedded inside the FIRST user turn — Gemma has no
 * dedicated system role.
 */
class GemmaChatTemplate : ChatTemplate {
    override val toolCallOpenTag: String = "<tool_call>"
    override val toolCallCloseTag: String = "</tool_call>"

    override val toolCallInstructions: String =
        "To call a tool, respond with ONLY:\n" +
            "$toolCallOpenTag{\"name\": \"tool_name\", \"arguments\": {...}}$toolCallCloseTag"

    override fun render(
        systemBlock: String?,
        history: List<Pair<String, String>>,
        userInput: String,
    ): String = buildString {
        append("<bos>")
        history.forEachIndexed { idx, (u, a) ->
            append("<start_of_turn>user\n")
            if (idx == 0 && systemBlock != null) append(systemBlock)
            append(u)
            append("<end_of_turn>\n")
            append("<start_of_turn>model\n")
            append(a)
            append("<end_of_turn>\n")
        }
        append("<start_of_turn>user\n")
        if (history.isEmpty() && systemBlock != null) append(systemBlock)
        append(userInput)
        append("<end_of_turn>\n")
        append("<start_of_turn>model\n")
    }

    override fun toolExchange(toolCallJson: String, toolResult: String): String =
        "$toolCallOpenTag$toolCallJson$toolCallCloseTag\n" +
            "<tool_result>$toolResult</tool_result>\n"
}

/**
 * Registry of model profiles known to the app. The active model is [current];
 * change that line to swap models. Add additional profiles here as new models
 * are validated.
 */
object Models {
    val GEMMA_4_E2B: ModelProfile = ModelProfile(
        displayName = "Gemma 4 E2B",
        fileName = "gemma-4-E2B-it.litertlm",
        maxTokens = 4000,
        template = GemmaChatTemplate(),
    )

    /** The model the app loads on startup. Swap this assignment to change models. */
    val current: ModelProfile = GEMMA_4_E2B
}
