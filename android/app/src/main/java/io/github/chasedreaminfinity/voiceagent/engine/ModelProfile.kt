package io.github.chasedreaminfinity.voiceagent.engine

/**
 * Single point of truth for everything that's specific to the underlying LLM
 * weights — the file name on disk, the KV-cache budget, and the sampler
 * defaults. The chat template (turn delimiters, tool-call wire format) lives
 * inside the `.litertlm` weights file and is applied internally by the
 * LiteRT-LM SDK; no app-side template is needed.
 *
 * **To switch the underlying model**, define a new [ModelProfile] and assign
 * it to [Models.current]. No other file in the codebase should mention a model
 * by name — `AgentEngine`, `LlmEngine`, `ChatViewModel`, and `ChatScreen` all
 * read from `Models.current` so the swap is a one-line change.
 *
 * The model swap is intentionally **not user-facing**: end users don't pick
 * the model. It's a developer/release-engineering concern.
 */
data class ModelProfile(
    /** Human-readable label (used in dev logs and the on-screen "model not found" hint). */
    val displayName: String,
    /** Filename in `getExternalFilesDir(null)/` — what `adb push` lands at. */
    val fileName: String,
    /** Max KV-cache tokens the engine should allocate. Match the model's training budget. */
    val maxTokens: Int,
    /** Sampling defaults — usually fine to leave at the model's recommended values. */
    val sampler: SamplerProfile = SamplerProfile(),
)

data class SamplerProfile(
    val topK: Int = 40,
    val topP: Double = 0.95,
    val temperature: Double = 1.0,
)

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
    )

    /** The model the app loads on startup. Swap this assignment to change models. */
    val current: ModelProfile = GEMMA_4_E2B
}
