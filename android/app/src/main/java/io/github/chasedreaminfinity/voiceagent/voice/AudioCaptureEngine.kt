package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Captures one utterance of mic audio per [start] call and emits the raw
 * 16-bit LE mono PCM at 16 kHz as [AudioCaptureEvent.Final]. Endpoints via
 * Silero VAD ([VadProcessor]); the capture loop exits as soon as VAD
 * transitions from speech back to silence (or the [MAX_UTTERANCE_SECONDS]
 * cap is hit, whichever comes first).
 *
 * Lives alongside [SpeechEngine]: that one stays for push-to-talk text mode
 * (where we want a transcript in the input field). This one is used in
 * voice-conversation mode so raw audio can be fed directly into Gemma's
 * multimodal input — see `LlmEngine.generateStream(audioBytes, ...)`.
 *
 * Output format matches what Gemma 4's audio modality expects: raw 16-bit
 * signed little-endian PCM, 16 kHz mono. LlmEngine wraps it in a WAV header
 * before handing it to the SDK (miniaudio decoder requires a container).
 */
class AudioCaptureEngine(private val context: Context) {

    sealed interface AudioCaptureEvent {
        /** Mic opened, recording started. */
        object Started : AudioCaptureEvent
        /** Speech endpointed. [pcm] is 16-bit LE mono 16 kHz, no header. */
        data class Final(val pcm: ByteArray) : AudioCaptureEvent
        data class Error(val message: String) : AudioCaptureEvent
    }

    private val _events = Channel<AudioCaptureEvent>(Channel.UNLIMITED)
    val events = _events.receiveAsFlow()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var captureJob: Job? = null

    /** Idempotent: a second [start] while already capturing is a no-op. */
    fun start() {
        if (captureJob?.isActive == true) {
            Log.d(TAG, "start() ignored — capture already active")
            return
        }
        captureJob = scope.launch { captureLoop() }
    }

    /** Cancels the active capture (if any) without emitting Final. */
    fun stop() {
        captureJob?.cancel()
        captureJob = null
    }

    fun release() {
        stop()
        _events.close()
    }

    private suspend fun captureLoop() {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _events.trySend(AudioCaptureEvent.Error("RECORD_AUDIO permission not granted"))
            return
        }

        val frameSamples = VadProcessor.FRAME_SAMPLES
        val frameBytes = frameSamples * 2
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            _events.trySend(AudioCaptureEvent.Error("AudioRecord.getMinBufferSize failed: $minBuf"))
            return
        }
        val bufBytes = maxOf(minBuf, frameBytes * 8)

        val rec = try {
            @Suppress("MissingPermission") // gated above
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
            )
        } catch (e: SecurityException) {
            _events.trySend(AudioCaptureEvent.Error("AudioRecord SecurityException: ${e.message}"))
            return
        } catch (e: IllegalArgumentException) {
            _events.trySend(AudioCaptureEvent.Error("AudioRecord init failed: ${e.message}"))
            return
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            _events.trySend(AudioCaptureEvent.Error("AudioRecord state=${rec.state}"))
            rec.release()
            return
        }

        val vad = try {
            VadProcessor(context)
        } catch (e: Exception) {
            rec.release()
            _events.trySend(AudioCaptureEvent.Error("VAD init failed: ${e.message}"))
            return
        }

        try {
            rec.startRecording()
            Log.d(TAG, "AudioRecord.startRecording() ok, emitting Started")
            _events.trySend(AudioCaptureEvent.Started)

            val frame = ShortArray(frameSamples)
            // Reused frame-byte staging buffer + LE view. Avoids ~31
            // ByteBuffer/byte[] allocations per second of recording.
            val frameBytesBuf = ByteArray(frameBytes)
            val frameBytesView = ByteBuffer.wrap(frameBytesBuf).order(ByteOrder.LITTLE_ENDIAN)
            val buffer = ByteArrayOutputStream(SAMPLE_RATE_HZ * 2 * 4) // ~4 s default
            val maxBytes = SAMPLE_RATE_HZ * 2 * MAX_UTTERANCE_SECONDS

            var inSpeech = false
            var sawSpeech = false
            var framesRead = 0
            var speechFrames = 0

            while (currentCoroutineContext().isActive) {
                val n = rec.read(frame, 0, frameSamples, AudioRecord.READ_BLOCKING)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) {
                        Log.w(TAG, "AudioRecord.read error: $n")
                        _events.trySend(AudioCaptureEvent.Error("AudioRecord.read error: $n"))
                        return
                    }
                    continue
                }
                if (n != frameSamples) continue // partial reads happen on cold start; skip

                frameBytesView.clear()
                for (i in 0 until n) frameBytesView.putShort(frame[i])
                buffer.write(frameBytesBuf, 0, n * 2)
                framesRead++

                val isSpeechNow = vad.isSpeech(frame)
                if (isSpeechNow) {
                    speechFrames++
                    if (!inSpeech) Log.d(TAG, "VAD speech-start (frame $framesRead)")
                    sawSpeech = true
                    inSpeech = true
                } else if (inSpeech && sawSpeech) {
                    val bytes = buffer.toByteArray()
                    Log.d(TAG, "VAD speech-end after $framesRead frames ($speechFrames speech), emitting Final ${bytes.size} bytes")
                    _events.trySend(AudioCaptureEvent.Final(bytes))
                    return
                }

                if (buffer.size() >= maxBytes) {
                    val bytes = buffer.toByteArray()
                    Log.w(TAG, "Hit MAX_UTTERANCE cap after $framesRead frames, emitting Final ${bytes.size} bytes")
                    _events.trySend(AudioCaptureEvent.Final(bytes))
                    return
                }
            }
        } finally {
            try { rec.stop() } catch (_: IllegalStateException) {}
            rec.release()
            vad.close()
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16000
        const val MAX_UTTERANCE_SECONDS = 60
        private const val TAG = "AudioCaptureEngine"
    }
}
