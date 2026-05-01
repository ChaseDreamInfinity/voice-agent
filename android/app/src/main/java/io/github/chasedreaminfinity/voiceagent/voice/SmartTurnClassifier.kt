package io.github.chasedreaminfinity.voiceagent.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jtransforms.fft.FloatFFT_1D

/**
 * On-device turn-completion classifier wrapping Pipecat's
 * [smart-turn-v3](https://huggingface.co/pipecat-ai/smart-turn-v3) ONNX
 * model. Given a short PCM clip, returns the probability that the
 * utterance is a *complete turn demanding response* — high probability
 * means real interrupt, low probability means backchannel / mid-thought
 * pause.
 *
 * Model files (~8.7 MB int8 quantized) are pushed via `adb` to
 * `<getExternalFilesDir(null)>/smart_turn/` rather than bundled in the
 * APK, mirroring the encoder + Kokoro delivery pattern. A second asset —
 * the precomputed Whisper mel filterbank, 64 KB — *is* bundled (under
 * `assets/smart_turn/mel_filters_80x201.bin`) because it's tiny and
 * would otherwise force every device to re-derive the Slaney-scale mel
 * coefficients in Kotlin.
 *
 * Preprocessing pipeline (matches `transformers.WhisperFeatureExtractor`
 * with `chunk_length=8`, parameters identical to those smart-turn was
 * trained against):
 *  1. Convert raw 16-bit LE mono PCM at 16 kHz to float32 in [-1, 1].
 *  2. Truncate to last 8 seconds OR left-pad with zeros to 128 000
 *     samples — i.e. user audio sits at the *end* of the input vector.
 *  3. Reflect-pad 200 samples on either side (Whisper's centered STFT).
 *  4. STFT with Hann-windowed n_fft=400, hop_length=160 → 800 frames.
 *  5. Magnitude squared, then Slaney-norm mel filterbank (80 bins,
 *     0–8 kHz) — applied via the precomputed asset.
 *  6. log10(max(mel, 1e-10)).
 *  7. Whisper normalize: `clip_min = log_spec.max() - 8.0`,
 *     `(max(log_spec, clip_min) + 4.0) / 4.0`.
 *  8. Result tensor: float32 (1, 80, 800).
 *
 * Inference itself is a ~10 ms ONNX call; preprocessing dominates the
 * runtime (~50–100 ms on Snapdragon arm64 in our measurements).
 *
 * **Fail-open**: missing model file → [initialize] returns false →
 * caller treats it as "classifier unavailable" and degrades gracefully.
 * No app-side functionality is *removed* by absence of the model — only
 * the SPEAKING-phase backchannel-vs-interrupt discrimination is.
 *
 * Threading: [classifyTurnCompletion] runs on `Dispatchers.Default` (CPU
 * bound). The native ORT session is itself thread-safe but we serialize
 * tensor lifecycles via a mutex — input/output tensors must be closed in
 * pairs and the JNI wrapper isn't generous about leaks.
 */
class SmartTurnClassifier(
    private val context: Context,
    private val modelFile: File,
) {

    /**
     * Production constructor: resolves the model file under
     * `<getExternalFilesDir(null)>/smart_turn/`. Same delivery pattern as
     * [io.github.chasedreaminfinity.voiceagent.memory.embeddings.OnnxEncoder]
     * — the directory is `mkdirs()`-ed in the app's own UID so a later
     * `adb push` lands somewhere the JVM can traverse.
     */
    constructor(context: Context) : this(
        context = context,
        modelFile = File(
            File(context.getExternalFilesDir(null), DIR_NAME).also { it.mkdirs() },
            MODEL_FILE_NAME,
        ),
    )

    private val mutex = Mutex()
    @Volatile private var loadAttempted = false
    @Volatile private var session: OrtSession? = null
    @Volatile private var melFilters: FloatArray? = null   // (N_FFT_BINS * N_MELS) row-major
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    // FFT instance can be reused across calls — JTransforms is stateless beyond
    // its precomputed twiddle tables.
    private val fft: FloatFFT_1D by lazy { FloatFFT_1D(N_FFT.toLong()) }
    private val hannWindow: FloatArray = FloatArray(N_FFT) { i ->
        // Periodic Hann (divisor is N, not N-1) — matches torch.stft's
        // default `window=hann_window(N_FFT)` which returns the periodic
        // variant. The symmetric variant would divide by N-1 and produce
        // a slightly different mel-spec at the frame boundaries.
        (0.5 - 0.5 * cos(2.0 * Math.PI * i / N_FFT)).toFloat()
    }

    fun isReady(): Boolean = session != null && melFilters != null

    /**
     * Lazy-load the ONNX session + bundled mel filterbank. Idempotent +
     * caches a "loadAttempted" flag so a missing model file doesn't get
     * retried on every classify call. Returns true iff both the model
     * file and the asset filterbank were loaded successfully.
     */
    suspend fun initialize(): Boolean = mutex.withLock {
        if (session != null && melFilters != null) return@withLock true
        if (loadAttempted) return@withLock false
        loadAttempted = true
        if (!modelFile.exists()) {
            Log.w(
                TAG,
                "smart-turn model file missing at ${modelFile.absolutePath}; " +
                    "backchannel discrimination disabled. Push it via adb to ${modelFile.parentFile?.absolutePath}.",
            )
            return@withLock false
        }
        try {
            val opts = OrtSession.SessionOptions()
            session = env.createSession(modelFile.absolutePath, opts)
            melFilters = loadMelFilters()
            Log.i(TAG, "smart-turn loaded; inputs=${session?.inputNames}, outputs=${session?.outputNames}")
            // Warm up: one synthetic inference so the first user-facing
            // call doesn't pay JIT / first-inference overhead (~200 ms on
            // some Snapdragon variants). 1 second of zero PCM is enough.
            withContext(Dispatchers.Default) {
                runCatching { runInference(FloatArray(N_SAMPLES)) }
                    .onFailure { Log.w(TAG, "smart-turn warm-up failed; first real call may be slow", it) }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "smart-turn init failed", e)
            session?.close(); session = null
            melFilters = null
            false
        }
    }

    /**
     * Classify a captured PCM clip. Returns the sigmoid probability that
     * the clip is a complete turn (i.e., a real interrupt, not a
     * backchannel). `null` on inference failure or if the classifier
     * isn't loaded — caller treats null the same as "low probability"
     * (drop as backchannel) so we err on the side of *not* interrupting.
     *
     * [pcm] is raw 16-bit little-endian mono samples at 16 kHz, the same
     * format `AudioCaptureEngine` emits via `AudioCaptureEvent.Final`. Up
     * to 8 s is used; longer clips are truncated to the last 8 s.
     */
    suspend fun classifyTurnCompletion(pcm: ByteArray): Float? = withContext(Dispatchers.Default) {
        if (!isReady()) return@withContext null
        try {
            val audio = pcmToFloat(pcm)
            runInference(audio)
        } catch (e: Exception) {
            Log.w(TAG, "smart-turn classify failed (pcm=${pcm.size} bytes)", e)
            null
        }
    }

    /**
     * Inference path used by both [classifyTurnCompletion] and the
     * warm-up. Takes a length-[N_SAMPLES] float32 audio buffer (already
     * truncated/left-padded). Computes the mel spectrogram and runs the
     * ONNX session in one shot.
     */
    private fun runInference(audio: FloatArray): Float {
        val sess = session ?: error("session not loaded")
        val mel = computeLogMelSpectrogram(audio)
        val tensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(mel),
            longArrayOf(1L, N_MELS.toLong(), N_FRAMES.toLong()),
        )
        try {
            sess.run(mapOf("input_features" to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val raw = result[0].value as Array<FloatArray>
                val logit = raw[0][0]
                return sigmoid(logit)
            }
        } finally {
            try { tensor.close() } catch (_: Exception) {}
        }
    }

    /**
     * Convert raw 16-bit LE PCM bytes to float32 in [-1, 1], left-padded
     * with zeros to exactly [N_SAMPLES] samples. Whisper expects audio
     * at the *end* of the buffer — anything older than 8 s is dropped.
     */
    private fun pcmToFloat(pcm: ByteArray): FloatArray {
        val out = FloatArray(N_SAMPLES)
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val srcSamples = pcm.size / 2
        val take = min(srcSamples, N_SAMPLES)
        val skipSamples = srcSamples - take      // older samples discarded
        val padFront = N_SAMPLES - take          // leading silence
        // Position to the first kept sample, then read `take` little-endian shorts.
        buf.position(skipSamples * 2)
        for (i in 0 until take) {
            out[padFront + i] = buf.short.toFloat() / 32768f
        }
        return out
    }

    /**
     * Compute the Whisper-style log-mel spectrogram from a length-
     * [N_SAMPLES] float audio buffer. Returns a flat row-major
     * `(N_MELS * N_FRAMES)` array — 80 mel bins × 800 frames.
     */
    private fun computeLogMelSpectrogram(audio: FloatArray): FloatArray {
        val filters = melFilters ?: error("mel filters not loaded")
        // Reflect-pad 200 samples on each side: torch.stft with center=True
        // pads the signal so frame index 0 is centered on sample 0. Without
        // this, our mel frames are misaligned vs Python's (a half-frame
        // shift) and the model's first ~1 ms of attention sees zeros that
        // shouldn't be there.
        val pad = N_FFT / 2
        val padded = FloatArray(audio.size + 2 * pad)
        for (i in 0 until pad) padded[i] = audio[pad - i]                          // reflect front
        System.arraycopy(audio, 0, padded, pad, audio.size)
        val tail = audio.size - 2
        for (i in 0 until pad) padded[audio.size + pad + i] = audio[tail - i]      // reflect back

        val out = FloatArray(N_MELS * N_FRAMES)
        val frameBuf = FloatArray(N_FFT)
        val magSq = FloatArray(N_FFT_BINS)

        // First pass: STFT → magnitude squared → mel filterbank → raw mel-spec
        // (we'll log10 + normalize in a second pass once we know the global max).
        val melSpec = FloatArray(N_MELS * N_FRAMES)
        for (frameIdx in 0 until N_FRAMES) {
            val start = frameIdx * HOP_LENGTH
            for (i in 0 until N_FFT) {
                frameBuf[i] = padded[start + i] * hannWindow[i]
            }
            // JTransforms realForward: in-place real FFT, packed output.
            //   buf[0]      = X[0]                (DC, real)
            //   buf[1]      = X[N/2]              (Nyquist, real)
            //   buf[2k]     = Re(X[k])  for k=1..N/2-1
            //   buf[2k+1]   = Im(X[k])  for k=1..N/2-1
            fft.realForward(frameBuf)
            magSq[0] = frameBuf[0] * frameBuf[0]
            magSq[N_FFT_BINS - 1] = frameBuf[1] * frameBuf[1]
            for (k in 1 until N_FFT_BINS - 1) {
                val re = frameBuf[2 * k]
                val im = frameBuf[2 * k + 1]
                magSq[k] = re * re + im * im
            }
            // mel = filters^T @ magSq: filters is (N_FFT_BINS, N_MELS) row-major,
            // i.e. filters[k * N_MELS + m] is the weight from FFT bin k to mel bin m.
            for (m in 0 until N_MELS) {
                var acc = 0f
                for (k in 0 until N_FFT_BINS) {
                    acc += magSq[k] * filters[k * N_MELS + m]
                }
                melSpec[m * N_FRAMES + frameIdx] = acc
            }
        }

        // log10(max(mel, 1e-10)) then Whisper normalize. The clamp ensures
        // log10's domain is positive even for an all-silence input, and
        // also guarantees logMax converges to log10(1e-10) ≈ -10 in that
        // case — never NEGATIVE_INFINITY.
        var logMax = Float.NEGATIVE_INFINITY
        for (i in melSpec.indices) {
            val v = max(melSpec[i], 1e-10f)
            val lv = log10(v.toDouble()).toFloat()
            out[i] = lv
            if (lv > logMax) logMax = lv
        }
        val clipMin = logMax - 8f
        for (i in out.indices) {
            val clipped = if (out[i] < clipMin) clipMin else out[i]
            out[i] = (clipped + 4f) / 4f
        }
        return out
    }

    /**
     * Load the bundled (N_FFT_BINS × N_MELS) Slaney-norm mel filterbank.
     * Stored row-major as float32 so direct memory map → FloatBuffer is
     * a single endian-aware read.
     */
    private fun loadMelFilters(): FloatArray {
        val expected = N_FFT_BINS * N_MELS * 4
        context.assets.open(MEL_FILTERS_ASSET).use { stream ->
            val bytes = stream.readBytes()
            check(bytes.size == expected) {
                "mel filters asset has size ${bytes.size}, expected $expected " +
                    "(${N_FFT_BINS} fft bins × $N_MELS mel bins × 4 bytes/float)"
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val arr = FloatArray(N_FFT_BINS * N_MELS)
            buf.get(arr)
            return arr
        }
    }

    fun close() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        melFilters = null
    }

    /**
     * Re-attempt initialization after a missing-file failure. Used by
     * [io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel.downloadSmartTurn]
     * — without this, the loadAttempted guard in [initialize] would
     * keep the engine permanently disabled within a process even after
     * the user downloads the model file in-app. Returns the same
     * `Boolean` as [initialize].
     *
     * Mutex held only during the state reset; [initialize] reacquires
     * it (Kotlin's `Mutex` isn't re-entrant). Concurrent
     * `classifyTurnCompletion` calls during reset see `isReady()` as
     * false momentarily, then true once init finishes.
     */
    suspend fun reload(): Boolean {
        mutex.withLock {
            try { session?.close() } catch (_: Exception) {}
            session = null
            melFilters = null
            loadAttempted = false
        }
        return initialize()
    }

    companion object {
        private const val TAG = "SmartTurnClassifier"

        const val DIR_NAME = "smart_turn"
        const val MODEL_FILE_NAME = "model.onnx"
        /** Alias for [MODEL_FILE_NAME] used by the in-app downloader. */
        const val MODEL_FILE: String = MODEL_FILE_NAME
        /**
         * HuggingFace `resolve/main` direct-download URL for the
         * smart-turn-v3.1 int8 ONNX. Used by `ChatViewModel.downloadSmartTurn`.
         * Verified accessible via HEAD on 2026-05-01.
         */
        const val DOWNLOAD_URL =
            "https://huggingface.co/pipecat-ai/smart-turn-v3/resolve/main/smart-turn-v3.1-cpu.onnx"
        /** Approximate size in bytes — for the download UI's progress %. */
        const val APPROXIMATE_BYTES: Long = 8_679_180L
        private const val MEL_FILTERS_ASSET = "smart_turn/mel_filters_80x201.bin"

        // All values are LOCKED to the Whisper Tiny preprocessing parameters
        // smart-turn-v3 was trained on. Don't tune these without retraining.
        private const val SAMPLE_RATE = 16000
        private const val N_FFT = 400
        private const val HOP_LENGTH = 160
        private const val N_MELS = 80
        private const val CHUNK_DURATION_SEC = 8
        private const val N_SAMPLES = SAMPLE_RATE * CHUNK_DURATION_SEC      // 128_000
        private const val N_FRAMES = N_SAMPLES / HOP_LENGTH                 // 800
        private const val N_FFT_BINS = N_FFT / 2 + 1                        // 201

        private fun sigmoid(x: Float): Float =
            (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()
    }
}
