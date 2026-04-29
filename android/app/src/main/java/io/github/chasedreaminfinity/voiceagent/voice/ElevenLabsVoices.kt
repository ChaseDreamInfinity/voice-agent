package io.github.chasedreaminfinity.voiceagent.voice

/**
 * Hardcoded preset voices for [ElevenLabsTtsEngine]. Picked from
 * ElevenLabs's standard library so they cover the multilingual model
 * `eleven_turbo_v2_5` cleanly. The TTS settings dialog renders these
 * by [displayName] and persists [id] under
 * [io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel.PREF_ELEVENLABS_VOICE_ID].
 *
 * Free-text voice IDs are intentionally excluded: an invalid ID causes
 * silent 404s every turn and triggers the routing layer's per-turn
 * sticky fallback to system TTS, which looks like a regression to the
 * user. Any preset added here must be a real ElevenLabs voice ID that
 * the multilingual model supports.
 */
data class ElevenLabsVoice(val id: String, val displayName: String)

object ElevenLabsVoices {
    // Voices from the "Eleven v3 Default" library (Nov 2024+). Older
    // legacy voices (Rachel, Charlotte, Domi, etc.) were moved to
    // subscription-only and now return HTTP 402 on the streaming
    // endpoint regardless of API key. Verified accessible on the free
    // tier as of 2026-04 by direct probing.
    val PRESETS: List<ElevenLabsVoice> = listOf(
        ElevenLabsVoice(id = "EXAVITQu4vr4xnSDxMaL", displayName = "Bella (soft, female)"),
        ElevenLabsVoice(id = "pFZP5JQG7iQjIQuC4Bku", displayName = "Lily (warm, female)"),
        ElevenLabsVoice(id = "JBFqnCBsd6RMkjVDRZzb", displayName = "George (warm, male)"),
        ElevenLabsVoice(id = "nPczCjzI2devNBz1zQrb", displayName = "Brian (narrative, male)"),
    )

    const val DEFAULT_VOICE_ID: String = "EXAVITQu4vr4xnSDxMaL"

    fun displayNameFor(id: String): String =
        PRESETS.firstOrNull { it.id == id }?.displayName ?: id
}
