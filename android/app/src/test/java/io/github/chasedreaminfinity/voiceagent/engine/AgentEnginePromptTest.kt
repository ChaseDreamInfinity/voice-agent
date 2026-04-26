package io.github.chasedreaminfinity.voiceagent.engine

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * Regression coverage for buildGemmaPrompt — the prior implementation duplicated
 * `<start_of_turn>user` opens when history was non-empty. Tests pin the structural
 * shape rather than exact whitespace.
 */
class AgentEnginePromptTest {

    private class CapturingLlm : LlmEngine(null) {
        var lastPrompt: String = ""
        override fun generateStream(prompt: String) = flowOf("ok").also { lastPrompt = prompt }
    }

    @Test
    fun `first turn no history puts SYSTEM in user turn`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm).run("hello").toList()
        val p = llm.lastPrompt
        // exactly one user turn opened, SYSTEM inside it, then model turn opens
        assertEquals(1, "<start_of_turn>user".countOccurrences(p))
        assertEquals(1, "<start_of_turn>model".countOccurrences(p))
        assertTrue(p.contains("[SYSTEM]"))
        assertTrue(p.contains("hello<end_of_turn>"))
        assertTrue(p.endsWith("<start_of_turn>model\n"))
    }

    @Test
    fun `multi-turn history has no duplicated turn opens`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm).run(
            "third user",
            history = listOf("first user" to "first model", "second user" to "second model"),
        ).toList()
        val p = llm.lastPrompt
        // 3 user turns total (2 history + 1 current), 3 model turns (2 history + 1 trailing open)
        assertEquals(3, "<start_of_turn>user".countOccurrences(p))
        assertEquals(3, "<start_of_turn>model".countOccurrences(p))
        // SYSTEM appears exactly once and is in the FIRST user turn
        assertEquals(1, "[SYSTEM]".countOccurrences(p))
        val firstUserStart = p.indexOf("<start_of_turn>user")
        val secondUserStart = p.indexOf("<start_of_turn>user", firstUserStart + 1)
        assertTrue(
            "SYSTEM must be inside the first user turn, before the second one starts",
            p.indexOf("[SYSTEM]") in firstUserStart..secondUserStart,
        )
        // History content is preserved
        assertTrue(p.contains("first user<end_of_turn>"))
        assertTrue(p.contains("first model<end_of_turn>"))
        assertTrue(p.contains("third user<end_of_turn>"))
    }

    @Test
    fun `system block lists registered tools`() = runTest {
        val llm = CapturingLlm()
        val agent = AgentEngine(llm)
        agent.registerTool(Tool("noop", "does nothing", "{}", { "" }))
        agent.run("hi").toList()
        val p = llm.lastPrompt
        assertTrue(p.contains("Available tools:"))
        assertTrue(p.contains("- noop: does nothing"))
        assertTrue(p.contains("<tool_call>"))
    }

    private fun String.countOccurrences(haystack: String): Int {
        var count = 0
        var idx = haystack.indexOf(this)
        while (idx >= 0) { count++; idx = haystack.indexOf(this, idx + length) }
        return count
    }
}
