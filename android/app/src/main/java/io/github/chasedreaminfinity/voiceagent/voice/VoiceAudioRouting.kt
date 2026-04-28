package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler

/**
 * Owns the audio mode + communication-device routing for the duration
 * of a voice-conversation session. Two concerns are bundled here
 * because they need to live or die together at the **voice-mode**
 * lifecycle, not the per-turn mic-capture lifecycle:
 *
 *   - **`MODE_IN_COMMUNICATION`**: the only mode in which the
 *     Snapdragon HAL pairs `AudioRecord(VOICE_COMMUNICATION)` with
 *     `AudioTrack(USAGE_VOICE_COMMUNICATION)` for AEC. Setting it
 *     requires the `MODIFY_AUDIO_SETTINGS` permission (see manifest);
 *     without that, the write is silently no-op'd on Android 14+.
 *
 *   - **Speaker routing**: in `MODE_IN_COMMUNICATION` + the
 *     voice-comm USAGE attribute, the default playback device is the
 *     small ear-piece speaker. Forcing the loud bottom speaker via
 *     `setCommunicationDevice` (API 31+) or `setSpeakerphoneOn`
 *     (legacy) is what makes TTS actually audible at arm's length.
 *
 * Lifecycle:
 *   - [acquire] on `enterVoiceMode()` — captures prior mode for
 *     symmetric restore, flips to IN_COMMUNICATION, picks the
 *     speaker.
 *   - [release] on `exitVoiceMode()` — clears the device, restores
 *     the prior mode.
 *
 * Why **not** in [AudioCaptureEngine]: the mic stops and restarts
 * across every TTS turn (half-duplex during SPEAKING). If audio mode
 * + routing are tied to the capture session they get torn down at the
 * start of every TTS reply, causing the second sentence onward to
 * route to the ear-piece while the first happens to catch the
 * still-transient speaker setup. Owning it at the higher level keeps
 * the routing stable for the entire conversation.
 *
 * Trade-off: forcing speaker also overrides a paired Bluetooth
 * headset. Acceptable for the current dev target; revisit by
 * preferring a non-speaker comm device when one is available.
 *
 * Threading: all callers (`ChatViewModel.enterVoiceMode` /
 * `exitVoiceMode` / `onCleared`) run on the Main dispatcher, so the
 * `acquired` flag's check-then-act doesn't need atomicity beyond
 * `@Volatile` for memory visibility. If a background-thread caller
 * is ever added, swap the two fields for an `AtomicBoolean` /
 * `AtomicInteger` pair to make the guard race-safe.
 */
class VoiceAudioRouting(private val context: Context) {

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile private var priorMode: Int = AudioManager.MODE_NORMAL
    @Volatile private var acquired: Boolean = false

    /**
     * Enter voice-conversation audio mode: switch to IN_COMMUNICATION
     * + force speaker routing. Idempotent — a second [acquire] without
     * an intervening [release] is a no-op.
     */
    fun acquire() = Profiler.latency("audio.routing.acquire") {
        if (acquired) return@latency
        priorMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        val routedToSpeaker = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker != null) audioManager.setCommunicationDevice(speaker) else false
        } else {
            @Suppress("DEPRECATION")
            run { audioManager.isSpeakerphoneOn = true; true }
        }
        acquired = true
        // Surface the no-speaker case at WARN so a degraded route
        // (e.g. BT-only device, or future API surface change) is
        // visible in field logs rather than buried at debug level.
        if (routedToSpeaker) {
            Log.d(TAG, "acquire: mode $priorMode -> ${audioManager.mode}, routedToSpeaker=true")
        } else {
            Log.w(
                TAG,
                "acquire: mode $priorMode -> ${audioManager.mode}, routedToSpeaker=false " +
                    "(no built-in speaker found in availableCommunicationDevices); " +
                    "TTS will play through whatever device the system picks",
            )
        }
    }

    /**
     * Exit voice-conversation audio mode: undo what [acquire] did.
     * Order matters — clear the comm device BEFORE restoring the
     * mode (some HALs no-op the routing setters outside
     * IN_COMMUNICATION).
     */
    fun release() = Profiler.latency("audio.routing.release") {
        if (!acquired) return@latency
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                run { audioManager.isSpeakerphoneOn = false }
            }
        } catch (_: Exception) {}
        try { audioManager.mode = priorMode } catch (_: Exception) {}
        acquired = false
        Log.d(TAG, "release: mode -> ${audioManager.mode}")
    }

    companion object {
        private const val TAG = "VoiceAudioRouting"
    }
}
