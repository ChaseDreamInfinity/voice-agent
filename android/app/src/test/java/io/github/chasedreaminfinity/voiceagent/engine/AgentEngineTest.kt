package io.github.chasedreaminfinity.voiceagent.engine

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Fake LlmEngine that returns scripted token sequences without touching Android APIs. */
private class FakeLlmEngine(private vararg val responses: String) : LlmEngine(null) {
    private var callCount = 0
    override fun generateStream(prompt: String) =
        flowOf(*responses.getOrNull(callCount++)?.split(" ")?.toTypedArray() ?: arrayOf(""))
}

class AgentEngineTest {

    @Test
    fun `plain response emitted as tokens`() = runTest {
        val llm = FakeLlmEngine("Hello how are you")
        val engine = AgentEngine(llm)
        val tokens = engine.run("hi").toList()
        assertEquals(listOf("Hello", "how", "are", "you"), tokens)
    }

    @Test
    fun `registered tool is invoked and result injected`() = runTest {
        // First LLM call returns a tool call; second returns the final answer
        val llm = FakeLlmEngine(
            "<tool_call>{\"name\":\"echo\",\"arguments\":{\"msg\":\"ping\"}}</tool_call>",
            "pong"
        )
        val engine = AgentEngine(llm)
        engine.registerTool(Tool(
            name = "echo",
            description = "echoes msg",
            parametersSchema = """{"msg":"string"}""",
            handler = { args -> args["msg"]?.toString()?.trim('"') ?: "?" }
        ))

        val tokens = engine.run("test").toList()
        assertTrue("expected 'pong' in output", tokens.contains("pong"))
    }

    @Test
    fun `unknown tool returns error gracefully`() = runTest {
        val llm = FakeLlmEngine(
            "<tool_call>{\"name\":\"no_such_tool\",\"arguments\":{}}</tool_call>",
            "I could not do that"
        )
        val engine = AgentEngine(llm)
        // No tools registered — should not throw
        val tokens = engine.run("test").toList()
        assertTrue(tokens.isNotEmpty())
    }

    @Test
    fun `history is included in prompt`() = runTest {
        var capturedPrompt = ""
        val llm = object : LlmEngine(null) {
            override fun generateStream(prompt: String) = flowOf("ok").also {
                capturedPrompt = prompt
            }
        }
        val engine = AgentEngine(llm)
        engine.run("second turn", history = listOf("first" to "response")).toList()
        assertTrue("prompt should contain prior user turn", capturedPrompt.contains("first"))
        assertTrue("prompt should contain prior assistant turn", capturedPrompt.contains("response"))
    }
}
