package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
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
 * Captures mic audio continuously across the entire voice-mode session and
 * emits one `SpeechStart` + one `Final` per utterance, with raw 16-bit LE
 * mono PCM at 16 kHz on the `Final`. Endpoints via Silero VAD
 * ([VadProcessor]); after each VAD speech→silence transition the loop
 * resets per-utterance state and keeps reading frames so the *next*
 * utterance's `SpeechStart` is detectable immediately. ChatViewModel uses
 * that signal to detect barge-in during THINKING/SPEAKING.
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
        /**
         * VAD reported speech-onset (first frame of the utterance after a
         * silence-or-cold-start). Fires once per utterance, before [Final].
         * Used by ChatViewModel to detect barge-in: when SpeechStart arrives
         * during THINKING/SPEAKING, the in-flight turn is cancelled and TTS
         * is stopped.
         */
        object SpeechStart : AudioCaptureEvent
        /** Speech endpointed. [pcm] is 16-bit LE mono 16 kHz, no header. */
        data class Final(val pcm: ByteArray) : AudioCaptureEvent
        data class Error(val message: String) : AudioCaptureEvent
    }

    private val _events = Channel<AudioCaptureEvent>(Channel.UNLIMITED)
    val events = _events.receiveAsFlow()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var captureJob: Job? = null

    // Mirrors the read-loop's local `inSpeech` so [ChatViewModel] can re-check
    // VAD state from another thread after its barge-in confirm window. Updated
    // inside the loop alongside the local; reads are uncoordinated and that's
    // fine — the worst case is a one-frame-stale answer (~32 ms), well below
    // the BARGE_IN_CONFIRM_MS gate ChatViewModel uses against this signal.
    @Volatile private var inSpeechVolatile = false

    /**
     * Snapshot of VAD's current speech-vs-silence verdict, exposed for
     * ChatViewModel's mid-TTS barge-in confirm-window: when [SpeechStart]
     * fires during SPEAKING, ChatViewModel waits and re-queries this to
     * decide whether the candidate was sustained speech (real interrupt)
     * vs a brief echo spike (drop).
     */
    fun isCurrentlySpeechActive(): Boolean = inSpeechVolatile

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
                // VOICE_COMMUNICATION (vs VOICE_RECOGNITION) routes through
                // Android's voice-processing pipeline, which on most Snapdragon
                // HALs applies hardware AEC. Required for barge-in: without it
                // the speaker's own TTS leaks back into the mic and the VAD
                // can't distinguish user speech from echo. No additional
                // permission beyond RECORD_AUDIO required (same as the
                // VOICE_RECOGNITION source we used previously).
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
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

        // Belt-and-braces software AEC on top of the audio source's HAL-level
        // processing. Some devices return a non-null AcousticEchoCanceler that
        // throws on setEnabled — best-effort, log and continue on failure.
        val aec = if (AcousticEchoCanceler.isAvailable()) {
            try {
                AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true }
            } catch (e: Exception) {
                Log.w(TAG, "AcousticEchoCanceler attach failed: ${e.message}")
                null
            }
        } else null
        // Explicitly disable AGC and NS for the duration of the session.
        // VOICE_COMMUNICATION pulls in the HAL's full voice-processing chain,
        // and on the Snapdragon HAL the AGC+NS pair attenuates user speech
        // hard while loud TTS plays through the speaker — Silero VAD then
        // sees the user's normal-volume voice at sub-threshold level and
        // doesn't fire SpeechStart unless the user nearly shouts. Disabling
        // both at the AudioEffect tier turns off the per-session HAL chain
        // for AGC/NS while leaving AEC intact (echo cancellation is what
        // actually prevents TTS leakage from masquerading as speech).
        val agc = if (AutomaticGainControl.isAvailable()) {
            try {
                AutomaticGainControl.create(rec.audioSessionId)?.also { it.enabled = false }
            } catch (e: Exception) {
                Log.w(TAG, "AutomaticGainControl attach failed: ${e.message}")
                null
            }
        } else null
        val ns = if (NoiseSuppressor.isAvailable()) {
            try {
                NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = false }
            } catch (e: Exception) {
                Log.w(TAG, "NoiseSuppressor attach failed: ${e.message}")
                null
            }
        } else null
        Log.d(TAG, "AudioRecord ready, AEC=${aec != null} AGC_disabled=${agc != null} NS_disabled=${ns != null}")

        // NOTE: audio mode (MODE_IN_COMMUNICATION) and communication-device
        // routing (speaker vs earpiece) used to be set + restored here per
        // capture session. That broke as soon as a turn started: the
        // mic-stop on enterSpeaking restored MODE_NORMAL + cleared the
        // speaker route asynchronously, and later sentences in the same
        // TTS reply hit the cleared state and came out the earpiece.
        // Audio routing is now owned by ChatViewModel for the whole
        // voice-mode lifecycle ([VoiceAudioRouting]) — survives the per-
        // turn capture stop/restart cycles. AcousticEchoCanceler.create
        // above still attaches the canceler; routing the playback path
        // through MODE_IN_COMMUNICATION is what makes it actually engage.
        Log.d(TAG, "AudioRecord initialized; audio mode owned by ChatViewModel.VoiceAudioRouting")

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
            // Bound the buffer's growth while we're not in speech. With mid-TTS
            // barge-in enabled the loop stays alive across SPEAKING and would
            // otherwise accumulate the entire TTS-playback period of frames
            // before the next utterance, leaving Final events front-loaded
            // with seconds of (mostly AEC'd) echo.
            //
            // Trim trigger threshold is 2× the cap so the trim fires at most
            // once per PREROLL_CAP_MS of accumulated silence — without the
            // headroom, the trim would fire on every single frame after the
            // first overflow (each ~32 ms write would exceed the cap by 1 KB
            // and trigger another `toByteArray()` + slice copy, ~5 MB/sec of
            // GC churn during long TTS playback).
            val prerollCapBytes = SAMPLE_RATE_HZ * 2 * PREROLL_CAP_MS / 1000
            val prerollTrimThresholdBytes = prerollCapBytes * 2

            var inSpeech = false
            var sawSpeech = false
            var totalFramesRead = 0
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
                totalFramesRead++

                // While VAD is in silence, periodically truncate the buffer to
                // its tail so we keep at most PREROLL_CAP_MS of pre-speech
                // context. ByteArrayOutputStream has no front-trim, so we
                // reset + rewrite the tail. The trim fires only after the
                // buffer has grown to 2× the cap, then drops back to 1× —
                // amortizes the toByteArray() + slice copy across the
                // additional PREROLL_CAP_MS instead of once per frame.
                if (!inSpeech && !sawSpeech && buffer.size() >= prerollTrimThresholdBytes) {
                    val all = buffer.toByteArray()
                    val tailStart = all.size - prerollCapBytes
                    buffer.reset()
                    buffer.write(all, tailStart, prerollCapBytes)
                }

                val isSpeechNow = vad.isSpeech(frame)
                if (isSpeechNow) {
                    speechFrames++
                    if (!inSpeech) {
                        Log.d(TAG, "VAD speech-start (frame $totalFramesRead)")
                        // Fire SpeechStart on the silence→speech transition.
                        // ChatViewModel uses this to detect barge-in during
                        // THINKING/SPEAKING; during LISTENING it's a no-op.
                        _events.trySend(AudioCaptureEvent.SpeechStart)
                    }
                    sawSpeech = true
                    inSpeech = true
                    inSpeechVolatile = true
                } else if (inSpeech && sawSpeech) {
                    val bytes = buffer.toByteArray()
                    Log.d(TAG, "VAD speech-end after $totalFramesRead frames ($speechFrames speech), emitting Final ${bytes.size} bytes")
                    _events.trySend(AudioCaptureEvent.Final(bytes))
                    // Reset per-utterance state and keep capturing — the
                    // loop runs for the whole voice-mode session so the
                    // next SpeechStart is detectable without another
                    // start() round-trip.
                    buffer.reset()
                    inSpeech = false
                    inSpeechVolatile = false
                    sawSpeech = false
                    speechFrames = 0
                    continue
                }

                if (buffer.size() >= maxBytes) {
                    val bytes = buffer.toByteArray()
                    Log.w(TAG, "Hit MAX_UTTERANCE cap after $totalFramesRead frames, emitting Final ${bytes.size} bytes")
                    _events.trySend(AudioCaptureEvent.Final(bytes))
                    buffer.reset()
                    inSpeech = false
                    inSpeechVolatile = false
                    sawSpeech = false
                    speechFrames = 0
                    continue
                }
            }
        } finally {
            try { rec.stop() } catch (_: IllegalStateException) {}
            try { aec?.release() } catch (_: Exception) {}
            try { agc?.release() } catch (_: Exception) {}
            try { ns?.release() } catch (_: Exception) {}
            rec.release()
            vad.close()
            // Audio mode + communication device routing are owned at the
            // voice-mode level by [ChatViewModel] / VoiceAudioRouting,
            // not here — they intentionally outlive any individual
            // capture session.
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16000
        const val MAX_UTTERANCE_SECONDS = 60
        // While VAD is in silence, retain only the last PREROLL_CAP_MS of
        // captured audio so the eventual Final event isn't front-padded with
        // the entire previous TTS-playback period. 500 ms is generously above
        // VadProcessor's internal 250 ms speech-onset debounce, so the speech
        // onset itself is never clipped; only pre-speech ambience is dropped.
        private const val PREROLL_CAP_MS = 500
        private const val TAG = "AudioCaptureEngine"
    }
}
