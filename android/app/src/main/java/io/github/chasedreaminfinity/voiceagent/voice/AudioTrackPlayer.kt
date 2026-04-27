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
 * Streams 24 kHz mono float-PCM samples through a single
 * [android.media.AudioTrack]. Used by [KokoroTtsEngine] to play the
 * Kokoro vocoder's output. Audio attributes mirror [SystemTtsEngine] —
 * `USAGE_VOICE_COMMUNICATION` + `CONTENT_TYPE_SPEECH` — so the
 * Snapdragon HAL's AEC reference path is unchanged. Half-duplex
 * during SPEAKING stays the same regardless of which engine is active
 * (mic is stopped from `ChatViewModel.enterSpeaking`).
 *
 * Lifecycle: [initialize] once; [write] per chunk; [awaitDrain] after
 * the final chunk to wait for playback completion; [flushAndStop] for
 * barge-in (releases the track — next [write] lazily recreates);
 * [shutdown] on engine teardown.
 */
class AudioTrackPlayer {

    @Volatile private var track: AudioTrack? = null
    @Volatile private var totalFramesWritten: Long = 0L

    // Latency instrumentation. [markTurnStart] captures the moment the
    // engine queues the first chunk of a new turn; the first [write]
    // after that emits a one-shot log line measuring the inference + IO
    // path. Reset by [flushAndStop] (barge-in or shutdown).
    @Volatile private var turnStartMs: Long = -1L

    /** Build the AudioTrack. Returns false if the platform refused. */
    fun initialize(): Boolean = try {
        ensureTrack()
        true
    } catch (e: Exception) {
        Log.w(TAG, "AudioTrack init failed", e)
        false
    }

    /**
     * Mark the start of a new turn for latency instrumentation. The
     * engine should call this on the first chunk of each user-initiated
     * reply (after a [flushAndStop] or fresh init). The next [write]
     * call will log time-to-first-audio-write so we can measure
     * inference + queueing + IO latency end-to-end.
     */
    fun markTurnStart() {
        turnStartMs = System.currentTimeMillis()
    }

    /**
     * Write [samples] (24 kHz mono float PCM, magnitude in [-1, 1]) to
     * the track. Suspends if the buffer is full; returns when the entire
     * buffer has been accepted by AudioTrack. Lazily recreates the track
     * if [flushAndStop] tore the previous one down.
     */
    suspend fun write(samples: FloatArray) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        val t = ensureTrack()
        // Latency log: first write of the turn carries the full
        // "user-perceived TTS startup" cost (sentence accumulation in
        // ChatViewModel + Kokoro inference + AudioTrack buffer fill).
        // Single-shot: subsequent writes don't log so we don't spam.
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

    /**
     * Suspends until the platform has played out everything currently
     * written. Polls `getPlaybackHeadPosition` against the total frame
     * count. Cancellation cuts the wait short — the caller must then
     * reset state via [flushAndStop] before reusing the player.
     */
    suspend fun awaitDrain() {
        val t = track ?: return
        while (coroutineContext.isActive) {
            // getPlaybackHeadPosition returns Int frames that wrap at 2^31
            // (~24h at 24 kHz). Cast to unsigned long for safety.
            val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            if (head >= totalFramesWritten) return
            delay(DRAIN_POLL_MS)
        }
    }

    /**
     * Halt playback immediately and discard any buffered samples. Used
     * for barge-in. Releases the track entirely — next [write] builds a
     * fresh one. AudioTrack creation is cheap (~ms on Snapdragon), and
     * tearing it down is the cleanest way to keep `totalFramesWritten`
     * synchronized with the playback head: AudioTrack's frame counter
     * doesn't reset on `flush()` / `stop()`, so reusing the same track
     * after a barge-in would mean translating the head position by an
     * offset that's awkward to reason about.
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
            AudioFormat.ENCODING_PCM_FLOAT,
        )
        // Need ~1 s of buffer to absorb Kokoro's per-sentence inference jitter
        // (a sentence inference can take ~0.5–1.5 s; the buffer has to hold
        // playback ahead of it). ENCODING_PCM_FLOAT = 4 bytes/frame for mono.
        val bufBytes = maxOf(minBuf, SAMPLE_RATE_HZ * Float.SIZE_BYTES)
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
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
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
        const val SAMPLE_RATE_HZ = 24_000
        private const val TAG = "AudioTrackPlayer"
        private const val DRAIN_POLL_MS = 25L
    }
}
