package io.github.chasedreaminfinity.voiceagent.voice

/**
 * Model presets for [ElevenLabsTtsEngine]. The settings dialog renders
 * these by [displayName] and persists [id] under
 * [io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel.PREF_ELEVENLABS_MODEL].
 *
 * Tradeoff is latency vs. expressiveness:
 *  - **Eleven v3**: noticeably more natural prosody and emotional
 *    range; ~2× the TTFB of Turbo v2.5 measured on a typical 4G/5G
 *    connection (~600–700 ms vs ~300–400 ms). Recommended default —
 *    voice-agent UX benefits more from natural intonation than from
 *    saving a few hundred ms per sentence.
 *  - **Turbo v2.5**: lowest-latency multilingual option that still
 *    sounds natural. Pick this for snappy back-and-forth at the cost
 *    of slightly flatter delivery.
 *
 * The two faster-but-lower-quality flash models and the higher-quality-
 * but-very-slow multilingual_v2 are intentionally not exposed — they
 * either trade quality below acceptable or latency above tolerable.
 */
data class ElevenLabsModel(val id: String, val displayName: String)

object ElevenLabsModels {
    val PRESETS: List<ElevenLabsModel> = listOf(
        ElevenLabsModel(id = "eleven_v3", displayName = "Eleven v3 (expressive)"),
        ElevenLabsModel(id = "eleven_turbo_v2_5", displayName = "Turbo v2.5 (low-latency)"),
    )

    const val DEFAULT_MODEL_ID: String = "eleven_v3"

    fun displayNameFor(id: String): String =
        PRESETS.firstOrNull { it.id == id }?.displayName ?: id
}
