package io.github.chasedreaminfinity.voiceagent.memory

import io.github.chasedreaminfinity.voiceagent.memory.embeddings.Encoder
import kotlin.math.sqrt

/**
 * Deterministic test encoder. Produces a sparse, L2-normalized vector
 * by hashing whitespace-split tokens into bins. Inputs that share tokens
 * have non-zero cosine; inputs with no overlapping tokens are orthogonal.
 *
 * Not a real semantic encoder — tests use this purely to verify that
 * MemoryStore wires write→index→top-k correctly. The on-device Onnx
 * encoder is exercised manually post-install.
 */
class FakeEncoder(private val dim: Int = 16) : Encoder {

    override suspend fun encode(text: String): FloatArray {
        val vec = FloatArray(dim)
        text.lowercase().split(Regex("\\W+")).filter { it.isNotEmpty() }.forEach { token ->
            val idx = (token.hashCode() and 0x7fffffff) % dim
            vec[idx] += 1f
        }
        var sumSq = 0f
        for (x in vec) sumSq += x * x
        val norm = sqrt(sumSq)
        if (norm > 0f) for (i in vec.indices) vec[i] /= norm
        return vec
    }
}
