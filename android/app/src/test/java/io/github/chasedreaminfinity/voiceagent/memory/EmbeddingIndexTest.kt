package io.github.chasedreaminfinity.voiceagent.memory

import io.github.chasedreaminfinity.voiceagent.memory.embeddings.EmbeddingIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class EmbeddingIndexTest {

    private fun unit(vararg components: Float): FloatArray {
        var sumSq = 0f
        for (x in components) sumSq += x * x
        val norm = sqrt(sumSq)
        return FloatArray(components.size) { components[it] / norm }
    }

    @Test fun `topK returns sorted-by-cosine`() {
        val idx = EmbeddingIndex()
        idx.put("a", unit(1f, 0f, 0f))
        idx.put("b", unit(1f, 1f, 0f))
        idx.put("c", unit(0f, 0f, 1f))

        val hits = idx.topK(query = unit(1f, 0f, 0f), k = 3)

        assertEquals(listOf("a", "b", "c"), hits.map { it.first })
        assertTrue("a is closest to itself (cosine 1.0)", hits[0].second > 0.99f)
        assertTrue("c is orthogonal", hits[2].second < 0.01f)
    }

    @Test fun `remove eliminates an id from results`() {
        val idx = EmbeddingIndex()
        idx.put("a", unit(1f, 0f))
        idx.put("b", unit(0f, 1f))
        assertTrue(idx.remove("a"))
        assertFalse("removing again is a no-op", idx.remove("a"))

        val hits = idx.topK(query = unit(1f, 0f), k = 3)
        assertEquals(listOf("b"), hits.map { it.first })
    }

    @Test fun `topK respects k bound`() {
        val idx = EmbeddingIndex()
        repeat(10) { i -> idx.put("e$i", unit(1f, i.toFloat() / 10f)) }
        assertEquals(3, idx.topK(unit(1f, 0f), k = 3).size)
        assertEquals(0, idx.topK(unit(1f, 0f), k = 0).size)
    }

    @Test fun `empty index returns empty list`() {
        val idx = EmbeddingIndex()
        assertEquals(emptyList<Pair<String, Float>>(), idx.topK(unit(1f), k = 5))
        assertTrue(idx.isEmpty())
    }
}
