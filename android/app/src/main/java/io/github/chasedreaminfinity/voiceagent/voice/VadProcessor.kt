package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import com.konovalov.vad.silero.Vad
import com.konovalov.vad.silero.VadSilero
import com.konovalov.vad.silero.config.FrameSize
import com.konovalov.vad.silero.config.Mode
import com.konovalov.vad.silero.config.SampleRate

/**
 * Thin wrapper over `android-vad` Silero. Each [isSpeech] call feeds one fixed-size
 * frame (16 kHz mono 16-bit PCM, 512 samples = 32 ms) and returns the *debounced*
 * "currently in continuous speech" boolean — `VadSilero` does its own
 * speech-/silence-duration counting internally, so callers just watch the
 * boolean transitions to detect endpoints.
 *
 * Frame size is locked at 512: Silero's supported set at 16 kHz is
 * {256, 512, 768, 1024, 1536}. 512 is the closest to the conventional 30 ms.
 */
class VadProcessor(
    context: Context,
    speechDurationMs: Int = 250,
    silenceDurationMs: Int = 800,
    mode: Mode = Mode.NORMAL,
) : AutoCloseable {

    private val vad: VadSilero = Vad.builder()
        .setContext(context)
        .setSampleRate(SAMPLE_RATE)
        .setFrameSize(FRAME_SIZE)
        .setMode(mode)
        .setSpeechDurationMs(speechDurationMs)
        .setSilenceDurationMs(silenceDurationMs)
        .build()

    fun isSpeech(frame: ShortArray): Boolean = vad.isSpeech(frame)

    override fun close() {
        vad.close()
    }

    companion object {
        val SAMPLE_RATE: SampleRate = SampleRate.SAMPLE_RATE_16K
        val FRAME_SIZE: FrameSize = FrameSize.FRAME_SIZE_512
        const val FRAME_SAMPLES: Int = 512
    }
}
