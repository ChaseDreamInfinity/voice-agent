package io.github.chasedreaminfinity.voiceagent.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Streams 16 kHz mono int16-PCM samples through a single
 * [android.media.AudioTrack]. Used by [ElevenLabsTtsEngine] to play the
 * `output_format=pcm_16000` byte stream the cloud returns.
 *
 * Sibling to [AudioTrackPlayer] (which is float32 @ 24 kHz for Kokoro).
 * Kept as a separate class rather than parameterizing the existing one
 * so Kokoro's hot path stays untouched and the 183 existing tests are
 * unaffected. Audio attributes match [SystemTtsEngine] —
 * `USAGE_VOICE_COMMUNICATION` + `CONTENT_TYPE_SPEECH` — so the
 * Snapdragon HAL's AEC reference path is identical regardless of which
 * TTS backend is active.
 *
 * Lifecycle: [initialize] once; [write] per chunk; [awaitDrain] after
 * the final chunk to wait for playback completion; [flushAndStop] for
 * barge-in (releases the track — next [write] lazily recreates);
 * [shutdown] on engine teardown.
 */
class Pcm16AudioTrackPlayer {

    @Volatile private var track: AudioTrack? = null
    @Volatile private var totalFramesWritten: Long = 0L

    @Volatile private var turnStartMs: Long = -1L

    fun initialize(): Boolean = try {
        ensureTrack()
        true
    } catch (e: Exception) {
        Log.w(TAG, "AudioTrack init failed", e)
        false
    }

    fun markTurnStart() {
        turnStartMs = System.currentTimeMillis()
    }

    /**
     * Write [samples] (16 kHz mono int16 PCM) to the track. Suspends if
     * the track buffer is full; returns once every sample has been
     * accepted by the OS audio buffer. Lazily recreates the track if
     * [flushAndStop] tore the previous one down.
     */
    suspend fun write(samples: ShortArray) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        val t = ensureTrack()
        val tStart = turnStartMs
        if (tStart > 0L) {
            Log.d(TAG, "first_audio_write_ms=${System.currentTimeMillis() - tStart}")
            turnStartMs = -1L
        }
        var off = 0
        while (off < samples.size && coroutineContext.isActive) {
            val written = t.write(samples, off, samples.size - off, AudioTrack.WRITE_BLOCKING)
            if (written < 0) {
                Log.w(TAG, "AudioTrack.write returned error $written")
                break
            }
            off += written
        }
        totalFramesWritten += samples.size
    }

    suspend fun awaitDrain() {
        val t = track ?: return
        while (coroutineContext.isActive) {
            // playbackHeadPosition wraps at 2^31 frames (~37 h at 16 kHz).
            // Cast to unsigned long to be safe.
            val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            if (head >= totalFramesWritten) return
            delay(DRAIN_POLL_MS)
        }
    }

    /**
     * Halt playback immediately and discard any buffered samples. Used
     * for barge-in. Releases the track entirely — next [write] builds a
     * fresh one (cheap, ~ms on Snapdragon). Tearing down rather than
     * reusing keeps `totalFramesWritten` aligned with `playbackHeadPosition`,
     * which doesn't reset on `flush()` / `stop()`.
     */
    fun flushAndStop() {
        val t = track
        track = null
        totalFramesWritten = 0L
        turnStartMs = -1L
        if (t != null) {
            try { t.pause() } catch (_: Exception) {}
            try { t.flush() } catch (_: Exception) {}
            try { t.stop() } catch (_: Exception) {}
            try { t.release() } catch (_: Exception) {}
        }
    }

    fun shutdown() {
        flushAndStop()
    }

    @Synchronized
    private fun ensureTrack(): AudioTrack {
        track?.let { return it }
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // ~1 s of buffer to absorb HTTP-streaming jitter (sentence TTFB
        // is ~250–400 ms; chunked-encoding stalls add up to similar).
        // ENCODING_PCM_16BIT = 2 bytes/frame for mono.
        val bufBytes = maxOf(minBuf, SAMPLE_RATE_HZ * Short.SIZE_BYTES)
        val newTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufBytes)
            .build()
        newTrack.play()
        track = newTrack
        return newTrack
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        private const val TAG = "Pcm16AudioTrackPlayer"
        private const val DRAIN_POLL_MS = 25L
    }
}
