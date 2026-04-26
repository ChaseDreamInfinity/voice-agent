package io.github.chasedreaminfinity.voiceagent.engine

import com.google.ai.edge.litertlm.ToolProvider
import com.google.ai.edge.litertlm.ToolSet
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * Tool-call dispatch is owned by the LiteRT-LM SDK now (`automaticToolCalling`
 * inside `ConversationConfig`). These tests cover only the AgentEngine ↔
 * LlmEngine wiring — that user input + history flow through unchanged. The
 * actual tool round-trip is exercised on-device per the plan's Step 7.
 */
class AgentEngineTest {

    private class CapturingLlm(private val response: String = "ok") : LlmEngine(null) {
        var lastUserInput: String = ""
        var lastHistory: List<Pair<String, String>> = emptyList()
        var lastSystemInstruction: String? = null
        override fun generateStream(
            userInput: String,
            history: List<Pair<String, String>>,
            systemInstruction: String?,
            tools: List<ToolProvider>,
        ): Flow<String> {
            lastUserInput = userInput
            lastHistory = history
            lastSystemInstruction = systemInstruction
            return flowOf(response)
        }
    }

    private object EmptyToolSet : ToolSet

    @Test
    fun `plain response emitted as tokens`() = runTest {
        val llm = CapturingLlm("hello world")
        val tokens = AgentEngine(llm, EmptyToolSet).run("hi").toList()
        assertEquals(listOf("hello world"), tokens)
        assertEquals("hi", llm.lastUserInput)
    }

    @Test
    fun `history is forwarded to LlmEngine`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm, EmptyToolSet).run(
            "third user",
            history = listOf("first user" to "first model", "second user" to "second model"),
        ).toList()
        assertEquals(2, llm.lastHistory.size)
        assertEquals("first user" to "first model", llm.lastHistory[0])
        assertEquals("second user" to "second model", llm.lastHistory[1])
    }

    @Test
    fun `system instruction is supplied`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm, EmptyToolSet).run("hi").toList()
        assertNotNull(llm.lastSystemInstruction)
        assertTrue(llm.lastSystemInstruction!!.contains("voice assistant"))
    }
}
