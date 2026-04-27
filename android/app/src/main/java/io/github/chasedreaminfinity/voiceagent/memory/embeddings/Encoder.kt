package io.github.chasedreaminfinity.voiceagent.memory.embeddings

/**
 * Sentence encoder. Maps text → fixed-dimension dense vector for cosine
 * retrieval. The vector is **L2-normalized** by contract — all callers
 * (including [EmbeddingIndex]) assume unit length so similarity reduces
 * to a dot product.
 *
 * Production binding is [OnnxEncoder], which loads a HuggingFace
 * sentence-transformers ONNX export + tokenizer.json at first use. JVM
 * tests use a deterministic fake. The interface is the test seam.
 *
 * `encode` returns null when the encoder can't run — most commonly
 * because the model files haven't been pushed to the device yet (see
 * the README's "Push the encoder model" section). Callers should treat
 * a null result as "skip embedding for this row" and degrade to the
 * existing recency-based retrieval, not as an error.
 */
interface Encoder {
    suspend fun encode(text: String): FloatArray?
}
