package io.github.chasedreaminfinity.voiceagent.engine

/**
 * Single point of truth for everything that's specific to the underlying LLM
 * weights — the file name on disk, the KV-cache budget, and the sampler
 * defaults. The chat template (turn delimiters, tool-call wire format) lives
 * inside the `.litertlm` weights file and is applied internally by the
 * LiteRT-LM SDK; no app-side template is needed.
 *
 * `Models.current` is mutable and *runtime-switchable* — `ChatViewModel`
 * exposes a model picker that closes the engine, updates `current`, and
 * re-initializes. Engines (`LlmEngine`, `AgentEngine`) read `current` lazily
 * at call time so the swap propagates without re-instantiating them.
 */
data class ModelProfile(
    /** Human-readable label (used in the model picker and the "model not found" hint). */
    val displayName: String,
    /** Filename in `getExternalFilesDir(null)/` — what `adb push` lands at. */
    val fileName: String,
    /** Max KV-cache tokens the engine should allocate. Match the model's training budget. */
    val maxTokens: Int,
    /** Sampling defaults — usually fine to leave at the model's recommended values. */
    val sampler: SamplerProfile = SamplerProfile(),
    /**
     * HuggingFace `resolve/main` direct-download URL for the file. Used by
     * the in-app downloader (`engine/Downloader.kt`) when the model is
     * missing — `adb push` is still supported as a power-user path. Null
     * means "no in-app downloader for this profile".
     */
    val downloadUrl: String? = null,
    /**
     * Approximate size in bytes for the download UI's progress percentage
     * and the "X.X GB will be downloaded" warning text. Reported via the
     * server's Content-Length header if [downloadUrl] is set, but having
     * a baked-in estimate keeps the UI from flickering during the brief
     * pre-headers window.
     */
    val approximateBytes: Long = 0L,
)

data class SamplerProfile(
    val topK: Int = 40,
    val topP: Double = 0.95,
    val temperature: Double = 1.0,
)

/**
 * Registry of model profiles known to the app. Add new profiles to [all]
 * to surface them in the picker. [current] is mutable and persists across
 * launches via `SharedPreferences` (see `VoiceAgentApp`).
 */
object Models {
    val GEMMA_4_E2B: ModelProfile = ModelProfile(
        displayName = "Gemma 4 E2B",
        fileName = "gemma-4-E2B-it.litertlm",
        maxTokens = 4000,
        downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
        approximateBytes = 2_583_085_056L, // ~2.4 GB; verified via HEAD 2026-05-01
    )

    val GEMMA_4_E4B: ModelProfile = ModelProfile(
        displayName = "Gemma 4 E4B",
        fileName = "gemma-4-E4B-it.litertlm",
        maxTokens = 4000,
        downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
        approximateBytes = 3_654_467_584L, // ~3.4 GB; verified via HEAD 2026-05-01
    )

    /** Order matters — this is the order shown in the picker dropdown. */
    val all: List<ModelProfile> = listOf(GEMMA_4_E2B, GEMMA_4_E4B)

    /**
     * The currently active model. Mutable; updated by `ChatViewModel.switchModel()`
     * (which also persists the choice). Engines read this lazily on every call so
     * a swap doesn't require re-injecting them.
     *
     * Default is E4B: it's measurably better at the two-pass audio transcription
     * path and at language matching when the conversation switches languages
     * mid-thread. E2B is available in [all] for comparison.
     */
    @Volatile
    var current: ModelProfile = GEMMA_4_E4B
}
