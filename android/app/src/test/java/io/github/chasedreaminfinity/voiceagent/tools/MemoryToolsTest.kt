package io.github.chasedreaminfinity.voiceagent.tools

import io.github.chasedreaminfinity.voiceagent.memory.FactCategory
import io.github.chasedreaminfinity.voiceagent.memory.FakeEpisodeDao
import io.github.chasedreaminfinity.voiceagent.memory.FakeFactDao
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryToolsTest {

    @Test fun `rememberFact persists with parsed category`() {
        val store = MemoryStore(FakeFactDao(), FakeEpisodeDao())
        val tools = MemoryTools(store)

        val result = tools.rememberFact("favorite_lang", "Kotlin", "preferences")

        assertTrue((result["status"] ?: "").contains("favorite_lang"))
        assertEquals(1, store.allFacts().size)
        assertEquals(FactCategory.PREFERENCES, store.allFacts()[0].category)
    }

    @Test fun `rememberFact normalizes key to snake_case lowercase`() {
        val store = MemoryStore(FakeFactDao(), FakeEpisodeDao())
        val tools = MemoryTools(store)

        tools.rememberFact("  Employer  ", "Globex", "demographics")

        assertEquals("employer", store.allFacts()[0].key)
    }

    @Test fun `rememberFact with unknown category falls back to OTHER`() {
        val store = MemoryStore(FakeFactDao(), FakeEpisodeDao())
        val tools = MemoryTools(store)

        tools.rememberFact("hobby", "climbing", "not-a-real-category")

        assertEquals(FactCategory.OTHER, store.allFacts()[0].category)
    }

    @Test fun `rememberFact rejects empty key or value`() {
        val store = MemoryStore(FakeFactDao(), FakeEpisodeDao())
        val tools = MemoryTools(store)

        val result = tools.rememberFact("", "value", "other")

        assertTrue(result.containsKey("error"))
        assertEquals(0, store.allFacts().size)
    }

    @Test fun `forgetFact removes by key`() {
        val store = MemoryStore(FakeFactDao(), FakeEpisodeDao())
        val tools = MemoryTools(store)

        tools.rememberFact("name", "Alice", "demographics")
        val result = tools.forgetFact("name")

        assertTrue((result["status"] ?: "").contains("forgot"))
        assertEquals(0, store.allFacts().size)
    }

    @Test fun `noteThis stores in working memory`() {
        val store = MemoryStore(FakeFactDao(), FakeEpisodeDao())
        val tools = MemoryTools(store)

        tools.noteThis("mood", "energetic")

        assertEquals(1, store.workingNotes().size)
        assertEquals("mood", store.workingNotes()[0].key)
        assertEquals("energetic", store.workingNotes()[0].value)
    }
}
