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
import java.nio.LongBuffer
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * On-device Kokoro-82M TTS via ONNX Runtime. English-only path; the
 * routing layer ([RoutingTtsEngine]) only ever delegates to this when
 * the detected language is `en*` and [initialize] returned true.
 *
 * Pipeline per sentence:
 *   text → [EnglishTextNormalizer] → [KokoroPhonemizer] (IPA) →
 *   [PhonemeTokenizer] (token IDs) → Kokoro ONNX (audio float32) →
 *   [AudioTrackPlayer]
 *
 * File layout (`<context.getExternalFilesDir(null)>/kokoro/`):
 *   - `model.onnx`              (default: q8f16, ~86 MB)
 *   - `voices/<voice>.bin`      (per-voice style table; default `af_heart`)
 *   - `vocab.json`              (Kokoro IPA→token id, ~5 KB)
 *   - `phoneme_dict.json`       (word→IPA dictionary; from lookbe/open-phonemizer-onnx)
 *
 * Files are pushed via `adb push`, never bundled. Missing any of them →
 * [initialize] returns false, the routing layer never sends sentences
 * here, and English continues to use [SystemTtsEngine].
 *
 * Threading: a single worker coroutine drains a [Channel] of sentence
 * jobs on `Dispatchers.IO`. ONNX runs serially per turn; AudioTrack write
 * is blocking, so each sentence's playback is fully buffered before the
 * next one is dispatched. [stop] cancels the worker and tears down the
 * AudioTrack — a fresh worker is started so the next [speak] doesn't
 * race with cancellation.
 */
class KokoroTtsEngine(
    private val rootDir: File,
    voiceName: String = DEFAULT_VOICE,
    private val speed: Float = 1.0f,
) : TtsEngineApi {

    constructor(context: Context, voiceName: String = DEFAULT_VOICE, speed: Float = 1.0f) : this(
        rootDir = File(context.getExternalFilesDir(null), KOKORO_DIR).also { it.mkdirs() },
        voiceName = voiceName,
        speed = speed,
    )

    private val modelFile = File(rootDir, MODEL_FILE)
    private val vocabFile = File(rootDir, VOCAB_FILE)
    private val voicesDir = File(rootDir, VOICES_DIR).also { it.mkdirs() }
    private val voiceFile = File(voicesDir, "$voiceName.bin")
    private val phonemizer = KokoroPhonemizer(
        phonemeDictFile = File(rootDir, PHONEME_DICT_FILE),
    )

    private val mutex = Mutex()
    @Volatile private var session: OrtSession? = null
    @Volatile private var tokenizer: PhonemeTokenizer? = null
    @Volatile private var voiceData: FloatArray? = null    // flat buffer of N * 256 floats
    private val player = AudioTrackPlayer()
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    @Volatile private var onDoneCallback: (() -> Unit)? = null
    @Volatile private var suppressOnDone: Boolean = false
    @Volatile private var xnnpackEnabled: Boolean = false
    // True between the first speak() of a turn and the next stop()/shutdown.
    // Used to call player.markTurnStart() exactly once per turn for the
    // latency log line in AudioTrackPlayer.
    @Volatile private var turnActive: Boolean = false

    private val workerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var queue: Channel<SentenceJob>? = null
    @Volatile private var workerJob: Job? = null

    override suspend fun initialize(): Boolean = mutex.withLock {
        if (session != null && tokenizer != null && voiceData != null) return@withLock true
        if (!modelFile.exists() || !vocabFile.exists() || !voiceFile.exists()) {
            Log.w(
                TAG,
                "kokoro files missing (model=${modelFile.exists()}, " +
                    "vocab=${vocabFile.exists()}, voice=${voiceFile.exists()}); " +
                    "Kokoro disabled. Push to ${rootDir.absolutePath}.",
            )
            return@withLock false
        }
        try {
            session = env.createSession(modelFile.absolutePath, sessionOptionsWithXnnpack())
            tokenizer = PhonemeTokenizer.fromJsonFile(vocabFile)
                ?: run { Log.w(TAG, "vocab parse failed"); return@withLock false }
            voiceData = readFloatLE(voiceFile)
            if (!player.initialize()) {
                Log.w(TAG, "AudioTrack init failed; Kokoro disabled")
                return@withLock false
            }
            Log.i(
                TAG,
                "kokoro loaded; inputs=${session?.inputNames}, outputs=${session?.outputNames}, " +
                    "voice_floats=${voiceData?.size}, xnnpack=$xnnpackEnabled",
            )
            // Warm-up: run a throw-away inference + a one-frame audio write
            // so the first user-facing sentence doesn't pay JIT / GPU
            // shader / AudioTrack-start costs. ~200-500 ms saved on the
            // first turn.
            try {
                val warmStart = System.currentTimeMillis()
                val warmIpa = phonemizer.phonemize("hello") ?: ""
                if (warmIpa.isNotBlank()) {
                    val warmTokens = tokenizer!!.encode(warmIpa)
                    val warmStyle = sliceStyle(voiceData!!, warmTokens.size)
                    inferKokoro(session!!, warmTokens, warmStyle)
                }
                Log.i(TAG, "warm-up completed in ${System.currentTimeMillis() - warmStart} ms")
            } catch (e: Exception) {
                Log.w(TAG, "warm-up failed (non-fatal)", e)
            }
            startWorker()
            true
        } catch (e: Exception) {
            Log.w(TAG, "kokoro init failed", e)
            session?.close(); session = null
            tokenizer = null
            voiceData = null
            false
        }
    }

    /** Locale gating: Kokoro only handles English. Non-English returns false. */
    override fun setLanguage(locale: Locale): Boolean =
        locale.language.equals("en", ignoreCase = true)

    override fun setLanguageTag(tag: String): Boolean =
        tag.lowercase().startsWith("en")

    override fun speak(chunk: String, isLast: Boolean) {
        if (isLast) suppressOnDone = false
        val q = queue ?: run {
            Log.w(TAG, "speak() before initialize(); dropping chunk")
            return
        }
        // Mark the turn-start moment for latency instrumentation. The
        // very next [AudioTrackPlayer.write] call after this is the
        // first audio of the turn — that's what we log against.
        if (!turnActive) {
            turnActive = true
            player.markTurnStart()
        }
        // Best-effort send. Channel is UNLIMITED so trySend always succeeds
        // unless the channel was just closed by stop() — in which case we'd
        // race a fresh startWorker(). Caller will retry on next turn.
        q.trySend(SentenceJob(chunk, isLast))
    }

    override fun stop() {
        suppressOnDone = true
        turnActive = false
        workerJob?.cancel()
        queue?.close()
        player.flushAndStop()
        // Restart so the next [speak] has a live channel + worker. The
        // engine should look like a fresh state after a barge-in: same
        // contract as SystemTtsEngine.
        if (session != null) startWorker()
    }

    override fun setOnDone(callback: () -> Unit) {
        onDoneCallback = callback
    }

    override fun shutdown() {
        workerJob?.cancel()
        queue?.close()
        try { session?.close() } catch (_: Exception) {}
        session = null
        tokenizer = null
        voiceData = null
        try { phonemizer.close() } catch (_: Exception) {}
        player.shutdown()
        workerScope.cancel()
    }

    private fun startWorker() {
        val ch = Channel<SentenceJob>(Channel.UNLIMITED)
        queue = ch
        workerJob = workerScope.launch {
            for (job in ch) {
                try {
                    processJob(job)
                } catch (e: Exception) {
                    Log.w(TAG, "process job failed", e)
                }
            }
        }
    }

    private suspend fun processJob(job: SentenceJob) {
        val sess = session ?: return
        val tok = tokenizer ?: return
        val voice = voiceData ?: return
        val text = job.chunk.trim()
        if (text.isEmpty()) {
            if (job.isLast) finishTurn()
            return
        }
        val tNormStart = System.currentTimeMillis()
        val normalized = EnglishTextNormalizer.normalize(text)
        // Strip terminal punctuation before phonemizing. Kokoro's vocab
        // includes `,.!?;:` as tokens that the model renders as
        // end-of-phrase pauses. When SentenceExtractor chunks a sentence
        // at a clause boundary, the trailing punctuation gets a *double*
        // pause — Kokoro's intra-audio prosody pause on the punctuation
        // token + a small inter-chunk gap from the next inference. That
        // sounds unnaturally long. Stripping the terminal punctuation
        // nudges Kokoro toward continuation prosody (no fall, no pause)
        // while leaving internal punctuation untouched (a comma inside
        // a chunk still cues the natural mini-pause). The trade-off:
        // turn-final sentences lose their period pause too, which most
        // listeners find more conversational rather than less natural.
        val forPhonemizer = normalized.trimEnd(*TRAILING_PUNCT)
        val tPhonStart = System.currentTimeMillis()
        val ipa = phonemizer.phonemize(forPhonemizer)
            ?: run {
                Log.w(TAG, "phonemize returned null; skipping chunk: ${preview(text)}")
                if (job.isLast) finishTurn()
                return
            }
        if (ipa.isBlank()) {
            Log.w(TAG, "phonemize returned blank; skipping: raw='${preview(text)}', norm='${preview(normalized)}'")
            if (job.isLast) finishTurn()
            return
        }
        val tokens = tok.encode(ipa)
        if (tokens.size > MAX_TOKENS) {
            Log.w(TAG, "tokens (${tokens.size}) exceed MAX_TOKENS=$MAX_TOKENS; truncating")
        }
        val safeTokens = if (tokens.size > MAX_TOKENS) tokens.copyOfRange(0, MAX_TOKENS) else tokens
        val styleVec = sliceStyle(voice, safeTokens.size)
        val tInferStart = System.currentTimeMillis()
        val rawAudio = inferKokoro(sess, safeTokens, styleVec)
        // Trim Kokoro's natural end-of-phrase silence from each chunk
        // before writing to AudioTrack. The model emits ~150–300 ms of
        // low-level decay at the tail of every utterance — that's
        // appropriate when speaking a single isolated sentence, but
        // when we're chaining clause-level chunks back-to-back the
        // trailing silence concatenates into a perceptible gap on top
        // of any natural prosodic pause from the punctuation we
        // already stripped. For the final chunk of a turn we keep a
        // small minimum tail so the audio doesn't cut abruptly into
        // [onDone] and the mic re-arm.
        val audio = trimTrailingSilence(rawAudio, keepTailMs = if (job.isLast) 80 else 0)
        val tDone = System.currentTimeMillis()
        Log.d(
            TAG,
            "chunk: raw=${preview(text)} | norm=${preview(forPhonemizer)} | ipa=${preview(ipa)} | " +
                "tokens=${safeTokens.size} | audio=${audio.size}smp (${audio.size * 1000L / 24000}ms, " +
                "trimmed ${rawAudio.size - audio.size}smp) | " +
                "norm=${tPhonStart - tNormStart}ms phon=${tInferStart - tPhonStart}ms infer=${tDone - tInferStart}ms" +
                if (job.isLast) " [LAST]" else "",
        )
        if (audio.isNotEmpty()) {
            player.write(audio)
        }
        if (job.isLast) finishTurn()
    }

    /**
     * Strip near-silent samples from the end of a Kokoro chunk. Walks
     * backward in [SILENCE_WINDOW_SAMPLES]-sized windows; stops once a
     * window's RMS exceeds the silence threshold. [keepTailMs] preserves
     * a minimum tail so the very last chunk of a turn doesn't cut
     * abruptly into the mic-re-arm callback.
     */
    private fun trimTrailingSilence(audio: FloatArray, keepTailMs: Int): FloatArray {
        if (audio.size < SILENCE_WINDOW_SAMPLES) return audio
        var end = audio.size
        var foundSpeech = false
        while (end >= SILENCE_WINDOW_SAMPLES) {
            var sumSq = 0f
            val from = end - SILENCE_WINDOW_SAMPLES
            for (i in from until end) sumSq += audio[i] * audio[i]
            val rms = kotlin.math.sqrt(sumSq / SILENCE_WINDOW_SAMPLES)
            if (rms > SILENCE_THRESHOLD_RMS) {
                foundSpeech = true
                break
            }
            end -= SILENCE_TRIM_STEP_SAMPLES
        }
        // Fully-silent chunks (Kokoro produced no audible content) drop
        // entirely — without this guard we'd return a small prefix of
        // zero-samples that still costs an AudioTrack hop.
        if (!foundSpeech) return FloatArray(0)
        // Guarantee a non-zero tail so playback never feels cut off.
        val keepTailSamples = keepTailMs * AudioTrackPlayer.SAMPLE_RATE_HZ / 1000
        end = (end + keepTailSamples).coerceAtMost(audio.size)
        return if (end >= audio.size) audio else audio.copyOfRange(0, end)
    }

    private fun preview(s: String): String {
        val one = s.replace('\n', ' ').replace(Regex("\\s+"), " ")
        return if (one.length <= 80) "\"$one\"" else "\"${one.take(77)}...\""
    }

    private suspend fun finishTurn() {
        player.awaitDrain()
        // Mark the turn closed so the next speak() call (without an
        // intervening stop()) re-fires markTurnStart for instrumentation.
        turnActive = false
        if (!suppressOnDone) onDoneCallback?.invoke()
    }

    /** Slice the (N, 1, 256) voice tensor at index `tokenCount`. */
    private fun sliceStyle(voice: FloatArray, tokenCount: Int): FloatArray {
        val rows = voice.size / STYLE_DIM
        val safeIdx = tokenCount.coerceIn(0, rows - 1)
        val out = FloatArray(STYLE_DIM)
        System.arraycopy(voice, safeIdx * STYLE_DIM, out, 0, STYLE_DIM)
        return out
    }

    private fun inferKokoro(sess: OrtSession, tokens: IntArray, style: FloatArray): FloatArray {
        val n = tokens.size
        val ids = LongArray(n) { tokens[it].toLong() }
        val idShape = longArrayOf(1L, n.toLong())
        val styleShape = longArrayOf(1L, STYLE_DIM.toLong())
        val speedShape = longArrayOf(1L)

        val idsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), idShape)
        val styleTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(style), styleShape)
        val speedTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(speed)), speedShape)
        val inputs = HashMap<String, OnnxTensor>(3)
        try {
            for (name in sess.inputNames) {
                inputs[name] = when {
                    name.equals("input_ids", ignoreCase = true) || name == "tokens" -> idsTensor
                    name.equals("style", ignoreCase = true) || name == "ref_s" -> styleTensor
                    name.equals("speed", ignoreCase = true) -> speedTensor
                    else -> {
                        Log.w(TAG, "unexpected kokoro input '$name'; skipping")
                        continue
                    }
                }
            }
            sess.run(inputs).use { result ->
                val raw = result[0].value
                return when (raw) {
                    is FloatArray -> raw
                    is Array<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        when (val first = raw[0]) {
                            is FloatArray -> first
                            else -> {
                                Log.w(TAG, "unexpected kokoro output element: ${first?.javaClass}")
                                FloatArray(0)
                            }
                        }
                    }
                    else -> {
                        Log.w(TAG, "unexpected kokoro output type: ${raw?.javaClass}")
                        FloatArray(0)
                    }
                }
            }
        } finally {
            try { idsTensor.close() } catch (_: Exception) {}
            try { styleTensor.close() } catch (_: Exception) {}
            try { speedTensor.close() } catch (_: Exception) {}
        }
    }

    /**
     * Try to build an [OrtSession.SessionOptions] with the XNNPACK
     * execution provider enabled — XNNPACK ships with the standard ORT
     * Android AAR and provides ARM SIMD-quantized kernels (int8 + fp16)
     * that are 1.3–2× faster than the default CPU EP for Kokoro's
     * q8f16 mixed precision model.
     *
     * If XNNPACK isn't available on the runtime (extremely unlikely
     * with onnxruntime-android 1.22.0, but possible if the AAR is ever
     * stripped down or the symbol changes name in a future ORT
     * release), fall back to a bare [OrtSession.SessionOptions]. The
     * try/catch guards against `NoSuchMethodError`,
     * `OrtException`, or any other runtime weirdness so that engine
     * init never fails on a recoverable path.
     */
    private fun sessionOptionsWithXnnpack(): OrtSession.SessionOptions {
        val opts = OrtSession.SessionOptions()
        return try {
            opts.addXnnpack(emptyMap())
            xnnpackEnabled = true
            opts
        } catch (e: Throwable) {
            Log.w(TAG, "XNNPACK provider unavailable; falling back to default CPU EP", e)
            xnnpackEnabled = false
            // Release the JNI-backed options object that already had
            // partial state from the failed addXnnpack call before we
            // construct a fresh one.
            try { opts.close() } catch (_: Exception) {}
            OrtSession.SessionOptions()
        }
    }

    private fun readFloatLE(file: File): FloatArray {
        val bytes = file.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val out = FloatArray(buf.remaining())
        buf.get(out)
        return out
    }

    private data class SentenceJob(val chunk: String, val isLast: Boolean)

    companion object {
        private const val TAG = "KokoroTtsEngine"
        const val KOKORO_DIR = "kokoro"
        const val MODEL_FILE = "model.onnx"
        const val VOCAB_FILE = "vocab.json"
        const val VOICES_DIR = "voices"
        const val PHONEME_DICT_FILE = "phoneme_dict.json"
        const val DEFAULT_VOICE = "af_heart"
        // Kokoro's style vector dimensionality, fixed by the model.
        private const val STYLE_DIM = 256
        // Hard cap on input length — Kokoro's pos-emb is bounded at 512.
        private const val MAX_TOKENS = 510

        // Trailing punctuation stripped from each chunk before phonemizing.
        // Kokoro renders these as end-of-phrase pauses; clause-chunked
        // chunks shouldn't carry that pause because the next chunk
        // arrives immediately. CJK punctuation included for completeness
        // even though Kokoro is English-only.
        private val TRAILING_PUNCT = charArrayOf(
            '.', ',', '!', '?', ';', ':', '—', '–', '…',
            '。', '，', '！', '？', '；', '：',
            ' ', '\t', '\n',
        )

        // Silence-trim parameters. 30 ms windows at 24 kHz; threshold is
        // about -46 dBFS (well below normal speech RMS of ~0.05–0.2).
        // Step granularity 10 ms so we round-down the trim point in
        // smallish increments — coarser steps could over-trim into the
        // tail of the last word.
        private const val SILENCE_WINDOW_SAMPLES = 720       // 30 ms
        private const val SILENCE_TRIM_STEP_SAMPLES = 240    // 10 ms
        private const val SILENCE_THRESHOLD_RMS = 0.005f
    }
}
