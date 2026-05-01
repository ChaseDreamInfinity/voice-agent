package io.github.chasedreaminfinity.voiceagent.memory.embeddings

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.LongBuffer
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * ONNX-backed sentence encoder. Pairs `model.onnx` (an ONNX export of a
 * sentence-transformers model) with `tokenizer.json` (HuggingFace fast
 * tokenizer config) — both delivered to
 * `<context.getExternalFilesDir(null)>/embeddings/`, either by the
 * in-app downloader (CloudDownload icon → "Sentence encoder") or by
 * `adb push` for power users, mirroring how Gemma is delivered. No
 * bundled APK assets, so APK size stays small.
 *
 * Tested model: `paraphrase-multilingual-MiniLM-L12-v2` (~118 MB ONNX,
 * 384-dim, 50+ languages — matches the app's CJK/EN voice-mode reach).
 *
 * Loading is **lazy on first encode call** and **fail-open**: if the
 * model files aren't there, `encode` returns null forever (until app
 * restart), and `MemoryStore` skips the embedding for that row. The
 * recency-based retrieval still works; semantic retrieval just degrades
 * to "off" until the user pushes the model.
 *
 * Threading: `encode` runs on `Dispatchers.IO`. The native ONNX session
 * is itself thread-safe (per onnxruntime docs) but we serialize tensor
 * lifecycles via a mutex anyway — input/output tensors must be closed
 * in pairs and the JNI wrapper isn't generous about leaks.
 */
class OnnxEncoder(
    private val modelFile: File,
    private val tokenizerFile: File,
) : Encoder {

    /**
     * Production constructor: resolves files under
     * `<getExternalFilesDir(null)>/embeddings/`. This mirrors how
     * Gemma is delivered — pushable via plain `adb push` (no run-as
     * needed) and visible at the user-facing
     * `/sdcard/Android/data/<package>/files/embeddings/` path.
     *
     * The directory is `mkdirs()`-ed in the app's own UID so a later
     * `adb push` lands in a directory the JVM can actually read. If
     * the directory is created by `adb shell mkdir` (i.e., as the
     * `shell` user, mode 770), the app can't traverse it and
     * `File.exists()` silently returns false.
     */
    constructor(context: Context) : this(
        modelFile = File(File(context.getExternalFilesDir(null), EMBEDDINGS_DIR).also { it.mkdirs() }, MODEL_FILE),
        tokenizerFile = File(File(context.getExternalFilesDir(null), EMBEDDINGS_DIR).also { it.mkdirs() }, TOKENIZER_FILE),
    )

    private val mutex = Mutex()
    @Volatile private var loadAttempted = false
    @Volatile private var session: OrtSession? = null
    @Volatile private var tokenizer: HuggingFaceTokenizer? = null
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    /**
     * Single encode. Returns null if the model files aren't present or
     * the underlying ONNX/tokenizer call throws. The model is loaded
     * once on first call and cached for the process lifetime.
     */
    override suspend fun encode(text: String): FloatArray? = withContext(Dispatchers.IO) {
        if (!ensureLoaded()) return@withContext null
        val sess = session ?: return@withContext null
        val tok = tokenizer ?: return@withContext null
        try {
            runEncode(sess, tok, text)
        } catch (e: Exception) {
            Log.w(TAG, "encode failed for text of len=${text.length}", e)
            null
        }
    }

    private suspend fun ensureLoaded(): Boolean = mutex.withLock {
        if (session != null && tokenizer != null) return@withLock true
        if (loadAttempted) return@withLock false   // we already tried and failed; don't keep retrying inside one process
        loadAttempted = true
        if (!modelFile.exists() || !tokenizerFile.exists()) {
            Log.w(
                TAG,
                "encoder files missing (model=${modelFile.exists()}, tokenizer=${tokenizerFile.exists()}); " +
                    "semantic retrieval disabled. Push them via adb to ${modelFile.parentFile?.absolutePath}.",
            )
            return@withLock false
        }
        try {
            session = env.createSession(modelFile.absolutePath, OrtSession.SessionOptions())
            tokenizer = HuggingFaceTokenizer.newInstance(tokenizerFile.toPath())
            Log.d(TAG, "encoder loaded; inputs=${session?.inputNames}, dim=??? (resolved on first encode)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "encoder init failed", e)
            session?.close(); session = null
            tokenizer?.close(); tokenizer = null
            false
        }
    }

    private fun runEncode(
        sess: OrtSession,
        tok: HuggingFaceTokenizer,
        text: String,
    ): FloatArray {
        val enc = tok.encode(text)
        val ids = enc.ids                  // long[]
        val mask = enc.attentionMask       // long[]
        val n = ids.size
        val shape = longArrayOf(1L, n.toLong())

        val inputs = HashMap<String, OnnxTensor>(3)
        try {
            // Build only the inputs the model actually declares — XLM-R-style
            // models often skip token_type_ids; some BERT exports include it.
            // Introspecting `inputNames` keeps us model-agnostic.
            for (name in sess.inputNames) {
                inputs[name] = when (name) {
                    "input_ids" -> OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape)
                    "attention_mask" -> OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape)
                    "token_type_ids" -> OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(n)), shape)
                    else -> {
                        Log.w(TAG, "unexpected ONNX input '$name'; passing zeros")
                        OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(n)), shape)
                    }
                }
            }
            sess.run(inputs).use { result ->
                // Sentence-transformers ONNX exports name the relevant
                // output `last_hidden_state` (shape [1, n, dim]). Index
                // [0] is the convention but not contractually
                // guaranteed — different opset / exporter versions can
                // emit pooler_output first (shape [1, dim],
                // Array<FloatArray>), and the ClassCastException would
                // be silently swallowed by the outer try/catch and
                // disable the encoder for the process lifetime. Look up
                // by name first, fall back to index 0 only when the
                // expected name is absent (also logging so the cause is
                // diagnosable).
                val hiddenTensor = result.get(LAST_HIDDEN_STATE_OUTPUT).orElse(null)
                    ?: result[0].also {
                        Log.w(TAG, "ONNX output '$LAST_HIDDEN_STATE_OUTPUT' missing; falling back to result[0] of ${sess.outputNames}")
                    }
                @Suppress("UNCHECKED_CAST")
                val hidden = (hiddenTensor.value as Array<Array<FloatArray>>)[0]
                return meanPoolAndNormalize(hidden, mask)
            }
        } finally {
            for (t in inputs.values) {
                try { t.close() } catch (_: Exception) {}
            }
        }
    }

    fun close() {
        try { session?.close() } catch (_: Exception) {}
        try { tokenizer?.close() } catch (_: Exception) {}
        session = null
        tokenizer = null
    }

    /**
     * Re-attempt initialization after a missing-file failure. Used by
     * [io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel.downloadEncoder]
     * — without this, the [loadAttempted] guard in [ensureLoaded]
     * would keep the encoder permanently disabled within a process
     * even after the user downloads the files in-app. Returns the
     * same `Boolean` as [ensureLoaded].
     *
     * The two mutex acquires are sequential (not nested) because
     * Kotlin's [Mutex] isn't re-entrant.
     */
    suspend fun reload(): Boolean {
        mutex.withLock {
            try { session?.close() } catch (_: Exception) {}
            try { tokenizer?.close() } catch (_: Exception) {}
            session = null
            tokenizer = null
            loadAttempted = false
        }
        return ensureLoaded()
    }

    companion object {
        private const val TAG = "OnnxEncoder"
        const val EMBEDDINGS_DIR = "embeddings"
        const val MODEL_FILE = "model.onnx"
        const val TOKENIZER_FILE = "tokenizer.json"
        // Output tensor name produced by sentence-transformers ONNX
        // exports. We look this up by name (vs taking output[0]) to
        // avoid a silent ClassCastException → encoder-disabled state
        // when an exporter version reorders outputs.
        private const val LAST_HIDDEN_STATE_OUTPUT = "last_hidden_state"

        /**
         * Mean-pool the last hidden state across tokens (weighted by the
         * attention mask), then L2-normalize. Standard sentence-
         * transformers pooling — matches what HuggingFace's
         * `sentence_transformers` library does on the Python side.
         */
        internal fun meanPoolAndNormalize(hidden: Array<FloatArray>, mask: LongArray): FloatArray {
            val n = hidden.size
            val dim = hidden[0].size
            val pooled = FloatArray(dim)
            var unmasked = 0
            for (i in 0 until n) {
                if (mask[i] != 0L) {
                    val row = hidden[i]
                    for (j in 0 until dim) pooled[j] += row[j]
                    unmasked++
                }
            }
            if (unmasked > 0) {
                val inv = 1f / unmasked
                for (j in 0 until dim) pooled[j] *= inv
            }
            // L2 normalize
            var sumSq = 0f
            for (j in 0 until dim) sumSq += pooled[j] * pooled[j]
            val norm = sqrt(sumSq)
            if (norm > 0f) {
                val inv = 1f / norm
                for (j in 0 until dim) pooled[j] *= inv
            }
            return pooled
        }
    }
}
