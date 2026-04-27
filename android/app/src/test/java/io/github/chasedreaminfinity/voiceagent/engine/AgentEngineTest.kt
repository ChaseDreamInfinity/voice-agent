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

    private class CapturingLlm(
        private val audioResponse: String = "transcript-output",
        private val textResponse: String = "reply-output",
        private val imageResponse: String = "image-reply-output",
    ) : LlmEngine(null) {
        var lastUserInput: String = ""
        var lastAudioBytes: ByteArray? = null
        var lastImageBytes: ByteArray? = null
        var lastHistory: List<HistoryTurn> = emptyList()
        var lastSystemInstruction: String? = null
        var lastTools: List<ToolProvider> = emptyList()
        // Per-overload captures so two-pass tests can inspect each stage.
        var audioSystemInstruction: String? = null
        var audioTools: List<ToolProvider> = emptyList()
        var textSystemInstruction: String? = null
        var textTools: List<ToolProvider> = emptyList()
        var imageUserInput: String? = null
        var imageSystemInstruction: String? = null
        var imageTools: List<ToolProvider> = emptyList()

        override fun generateStream(
            userInput: String,
            history: List<HistoryTurn>,
            systemInstruction: String?,
            tools: List<ToolProvider>,
        ): Flow<String> {
            lastUserInput = userInput
            lastHistory = history
            lastSystemInstruction = systemInstruction
            lastTools = tools
            textSystemInstruction = systemInstruction
            textTools = tools
            return flowOf(textResponse)
        }
        override fun generateStream(
            audioBytes: ByteArray,
            history: List<HistoryTurn>,
            systemInstruction: String?,
            tools: List<ToolProvider>,
        ): Flow<String> {
            lastAudioBytes = audioBytes
            lastHistory = history
            lastSystemInstruction = systemInstruction
            lastTools = tools
            audioSystemInstruction = systemInstruction
            audioTools = tools
            return flowOf(audioResponse)
        }
        override fun generateStream(
            userInput: String,
            imageJpeg: ByteArray,
            history: List<HistoryTurn>,
            systemInstruction: String?,
            tools: List<ToolProvider>,
        ): Flow<String> {
            lastUserInput = userInput
            lastImageBytes = imageJpeg
            lastHistory = history
            lastSystemInstruction = systemInstruction
            lastTools = tools
            imageUserInput = userInput
            imageSystemInstruction = systemInstruction
            imageTools = tools
            return flowOf(imageResponse)
        }
    }

    private object EmptyToolSet : ToolSet

    @Test
    fun `plain response emitted as tokens`() = runTest {
        val llm = CapturingLlm(textResponse = "hello world")
        val tokens = AgentEngine(llm, EmptyToolSet).run("hi").toList()
        assertEquals(listOf("hello world"), tokens)
        assertEquals("hi", llm.lastUserInput)
    }

    @Test
    fun `history is forwarded to LlmEngine`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm, EmptyToolSet).run(
            "third user",
            history = listOf(
                HistoryTurn("first user", "first model"),
                HistoryTurn("second user", "second model"),
            ),
        ).toList()
        assertEquals(2, llm.lastHistory.size)
        assertEquals(HistoryTurn("first user", "first model"), llm.lastHistory[0])
        assertEquals(HistoryTurn("second user", "second model"), llm.lastHistory[1])
    }

    @Test
    fun `system instruction is supplied`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm, EmptyToolSet).run("hi").toList()
        assertNotNull(llm.lastSystemInstruction)
        assertTrue(llm.lastSystemInstruction!!.contains("voice assistant"))
    }

    @Test
    fun `audio overload runs two-pass transcribe-then-reply`() = runTest {
        val llm = CapturingLlm(audioResponse = "现在几点", textResponse = "下午五点")
        val pcm = ByteArray(8) { it.toByte() }
        var captured: String? = null
        val tokens = AgentEngine(llm, EmptyToolSet)
            .run(pcm, history = emptyList(), onTranscript = { captured = it })
            .toList()

        // Pass 1 saw the audio bytes
        assertArrayEquals(pcm, llm.lastAudioBytes)
        // onTranscript fired with pass 1's output (the verbatim transcript)
        assertEquals("现在几点", captured)
        // Pass 2 received the transcript as text input
        assertEquals("现在几点", llm.lastUserInput)
        // Visible flow emits pass 2's text reply, not pass 1's transcript
        assertEquals(listOf("下午五点"), tokens)
    }

    @Test
    fun `audio pass 1 has no tools and uses transcribe-only system instruction`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm, EmptyToolSet).run(ByteArray(4), onTranscript = {}).toList()
        assertEquals(0, llm.audioTools.size)
        assertNotNull(llm.audioSystemInstruction)
        assertTrue(
            "audio pass should use transcribe-only instruction",
            llm.audioSystemInstruction!!.contains("Transcribe", ignoreCase = true),
        )
    }

    @Test
    fun `audio pass 2 uses normal text-mode system instruction and tools`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm, EmptyToolSet).run(ByteArray(4), onTranscript = {}).toList()
        // Pass 2 = text turn with the persistent tool set (EmptyToolSet here)
        assertEquals(1, llm.textTools.size)
        assertNotNull(llm.textSystemInstruction)
        assertTrue(llm.textSystemInstruction!!.contains("voice assistant"))
    }

    @Test
    fun `text overload omits transcribe-only instruction`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm, EmptyToolSet).run("hi").toList()
        // The text path's system instruction should not include the
        // transcribe-only directive that pass-1 of the audio path uses.
        // Match the actual TRANSCRIBE_INSTRUCTION prefix, not a paraphrase.
        assertFalse(llm.lastSystemInstruction!!.contains("Transcribe the user's spoken audio"))
    }

    @Test
    fun `audio+image overload routes pass 2 through image generateStream`() = runTest {
        val llm = CapturingLlm(
            audioResponse = "what is this",
            imageResponse = "a coffee mug",
        )
        val pcm = ByteArray(8) { it.toByte() }
        val jpeg = ByteArray(16) { (it + 100).toByte() }
        var captured: String? = null
        val tokens = AgentEngine(llm, EmptyToolSet)
            .run(pcm, imageJpeg = jpeg, history = emptyList(), onTranscript = { captured = it })
            .toList()

        // Pass 1 still audio-only; image is OMITTED from transcribe.
        assertArrayEquals(pcm, llm.lastAudioBytes)
        assertEquals("what is this", captured)
        // Pass 2 went through the image overload with transcript as text.
        assertArrayEquals(jpeg, llm.lastImageBytes)
        assertEquals("what is this", llm.imageUserInput)
        // Visible flow emits pass 2's image-aware reply.
        assertEquals(listOf("a coffee mug"), tokens)
    }

    @Test
    fun `audio+null image falls through to text-only pass 2`() = runTest {
        val llm = CapturingLlm(audioResponse = "hi", textResponse = "hello")
        val pcm = ByteArray(4)
        AgentEngine(llm, EmptyToolSet)
            .run(pcm, imageJpeg = null, history = emptyList(), onTranscript = {})
            .toList()
        // Image overload was NOT invoked; pass 2 went through the text path.
        assertNull(llm.lastImageBytes)
        assertEquals("hi", llm.lastUserInput)
    }

    @Test
    fun `audio+image pass 2 carries persistent tools and full system instruction`() = runTest {
        val llm = CapturingLlm()
        AgentEngine(llm, EmptyToolSet).run(
            ByteArray(4), imageJpeg = ByteArray(2), history = emptyList(), onTranscript = {},
        ).toList()
        // Pass 2's image overload should see tools + base system instruction
        // (mirror of the text-pass-2 contract for the no-image path).
        assertEquals(1, llm.imageTools.size)
        assertNotNull(llm.imageSystemInstruction)
        assertTrue(llm.imageSystemInstruction!!.contains("voice assistant"))
    }

    @Test
    fun `production default strips all history images`() = runTest {
        // The SDK enforces an exact image count per prompt against
        // EngineConfig.maxNumImages, so multi-image conversation is parked.
        // MAX_PRIOR_IMAGES is 0 today, which means capHistoryImages must
        // null every history image before the LLM call. This test guards
        // that contract — flipping the constant without verifying SDK
        // behaviour would re-introduce the INVALID_ARGUMENT crash.
        val llm = CapturingLlm()
        val priorImg = ByteArray(8) { (it + 50).toByte() }
        val currentImg = ByteArray(8) { it.toByte() }
        AgentEngine(llm, EmptyToolSet).run(
            audioBytes = ByteArray(4),
            imageJpeg = currentImg,
            history = listOf(HistoryTurn("show me", "ok", priorImg)),
            onTranscript = {},
        ).toList()
        assertEquals(1, llm.lastHistory.size)
        assertNull("history images stripped at production cap=0", llm.lastHistory[0].image)
    }

    @Test
    fun `capHistoryImages keeps the N most recent images when N greater than zero`() = runTest {
        // Tests the cap function's correctness independent of production
        // default; future SDK rounds may bump MAX_PRIOR_IMAGES > 0 once
        // multi-image conversation is unblocked. Walks reverse and keeps
        // exactly maxPriorImages images, oldest first to be evicted.
        val older = ByteArray(4) { 1 }
        val newer = ByteArray(4) { 2 }
        val capped = AgentEngine.capHistoryImages(
            listOf(
                HistoryTurn("first", "a", older),
                HistoryTurn("second", "b", newer),
            ),
            maxPriorImages = 1,
        )
        assertNull("oldest image should be evicted", capped[0].image)
        assertArrayEquals("most recent image survives", newer, capped[1].image)
    }

    @Test
    fun `audio with empty transcript falls back to placeholder`() = runTest {
        val llm = CapturingLlm(audioResponse = "   ", textResponse = "ok")
        var captured: String? = null
        AgentEngine(llm, EmptyToolSet)
            .run(ByteArray(4), onTranscript = { captured = it })
            .toList()
        // Pass 1 returned only whitespace; agent.run substitutes a placeholder
        // so pass 2 still has something to feed the model and onTranscript
        // never fires with an empty string.
        assertEquals("[unintelligible audio]", captured)
        assertEquals("[unintelligible audio]", llm.lastUserInput)
    }
}
