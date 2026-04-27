package io.github.chasedreaminfinity.voiceagent.memory.embeddings

/**
 * In-memory cosine index over fact / episode embeddings.
 *
 * All vectors stored are assumed to be **L2-normalized** (the [Encoder]
 * contract guarantees this), so cosine similarity collapses to a dot
 * product — single multiply-add loop, no per-query renormalization.
 *
 * Brute-force scan is appropriate for this scale: at the few-hundred to
 * low-thousand entry range we expect, an O(n·dim) scan over 384-dim
 * vectors is sub-millisecond on a Snapdragon 8 Elite. ANN libraries
 * (hnswlib, faiss) only pay off past ~10k entries; if memory grows past
 * that, swap this implementation without touching MemoryStore.
 *
 * Not thread-safe on its own — MemoryStore's per-instance mutex wraps
 * mutations + queries. (Adding a ReentrantReadWriteLock here would be
 * easy; punted because the call site already serializes.)
 */
class EmbeddingIndex {

    // LinkedHashMap keeps insertion order — useful for deterministic
    // tie-breaking when two entries have identical cosine scores.
    private val rows = LinkedHashMap<String, FloatArray>()

    fun put(id: String, vec: FloatArray) {
        rows[id] = vec
    }

    fun remove(id: String): Boolean = rows.remove(id) != null

    fun size(): Int = rows.size

    fun isEmpty(): Boolean = rows.isEmpty()

    fun contains(id: String): Boolean = rows.containsKey(id)

    /**
     * Top-[k] entries by cosine similarity (== dot product on L2-
     * normalized vectors). Returned list is sorted by score DESC; ties
     * keep insertion order. Empty list when the index is empty or [k]
     * is non-positive.
     */
    fun topK(query: FloatArray, k: Int): List<Pair<String, Float>> {
        if (k <= 0 || rows.isEmpty()) return emptyList()
        val dim = query.size
        val scored = ArrayList<Pair<String, Float>>(rows.size)
        for ((id, vec) in rows) {
            if (vec.size != dim) continue   // dim mismatch shouldn't happen but guard anyway
            var dot = 0f
            for (i in 0 until dim) dot += query[i] * vec[i]
            scored.add(id to dot)
        }
        // Stable sort DESC. List.sortedByDescending uses TimSort which
        // is stable, so insertion-order ties are preserved.
        return scored.sortedByDescending { it.second }.take(k)
    }
}
