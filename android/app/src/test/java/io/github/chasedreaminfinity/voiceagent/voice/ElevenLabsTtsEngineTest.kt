package io.github.chasedreaminfinity.voiceagent.voice

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.Locale

class ElevenLabsTtsEngineTest {

    @Test
    fun `initialize returns false when api key is blank`() = runBlocking {
        val engine = ElevenLabsTtsEngine(apiKey = "", voiceId = "v1")
        assertFalse(engine.initialize())
    }

    @Test
    fun `initialize returns false when api key is whitespace only`() = runBlocking {
        val engine = ElevenLabsTtsEngine(apiKey = "   ", voiceId = "v1")
        assertFalse(engine.initialize())
    }

    @Test
    fun `setLanguage returns false before successful init`() = runBlocking {
        val engine = ElevenLabsTtsEngine(apiKey = "", voiceId = "v1")
        engine.initialize() // false — apiKey blank
        assertFalse(engine.setLanguage(Locale.ENGLISH))
        assertFalse(engine.setLanguageTag("zh"))
    }

    @Test
    fun `request body has text and model_id fields with default model`() {
        val body = ElevenLabsTtsEngine.buildRequestBody("hello world")
        val obj = Json.parseToJsonElement(body).jsonObject
        assertEquals("hello world", obj["text"]?.jsonPrimitive?.content)
        // Default model id is whatever ElevenLabsModels currently
        // recommends — pinning the constant rather than the literal so
        // a future swap doesn't silently break the contract.
        assertEquals(
            ElevenLabsModels.DEFAULT_MODEL_ID,
            obj["model_id"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `request body honors explicit model id`() {
        val body = ElevenLabsTtsEngine.buildRequestBody(
            text = "hello",
            modelId = "eleven_turbo_v2_5",
        )
        val obj = Json.parseToJsonElement(body).jsonObject
        assertEquals("eleven_turbo_v2_5", obj["model_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `request body escapes embedded quotes and newlines`() {
        val body = ElevenLabsTtsEngine.buildRequestBody("she said \"hi\"\nback")
        val obj = Json.parseToJsonElement(body).jsonObject
        assertEquals("she said \"hi\"\nback", obj["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun `setVoiceId is no-op when value unchanged`() {
        val engine = ElevenLabsTtsEngine(apiKey = "", voiceId = "v1")
        // No exception, idempotent.
        engine.setVoiceId("v1")
        engine.setVoiceId("v1")
        // Switching to a real voice doesn't crash either.
        engine.setVoiceId(ElevenLabsVoices.DEFAULT_VOICE_ID)
    }

    @Test
    fun `setModelId is no-op when value unchanged`() {
        val engine = ElevenLabsTtsEngine(
            apiKey = "",
            modelId = ElevenLabsModels.DEFAULT_MODEL_ID,
        )
        engine.setModelId(ElevenLabsModels.DEFAULT_MODEL_ID)
        engine.setModelId(ElevenLabsModels.DEFAULT_MODEL_ID)
        // Switching to a different real preset is also non-throwing.
        engine.setModelId("eleven_turbo_v2_5")
    }

    @Test
    fun `setApiKey blank-to-blank is no-op and reports unavailable`() {
        val engine = ElevenLabsTtsEngine(apiKey = "")
        // Blank → blank: no transition, still unavailable.
        assertFalse(engine.setApiKey(""))
        assertFalse(engine.isAvailable())
    }

    @Test
    fun `setApiKey from blank-to-set leaves engine pending init`() {
        val engine = ElevenLabsTtsEngine(apiKey = "")
        // The setter itself does not initialize (initialize is suspend
        // and runs on IO via the routing layer's lateInitScope), so the
        // engine still reports unavailable until the caller invokes
        // initialize. The setter returns the post-set state.
        assertFalse(engine.setApiKey("sk_test_value"))
        assertFalse(engine.isAvailable())
        // Caller (RoutingTtsEngine.reload) is expected to call
        // initialize() to flip availability — covered on-device.
    }

    @Test
    fun `stop before init is safe`() {
        // No init → no worker → no AudioTrack. stop() must not throw.
        val engine = ElevenLabsTtsEngine(apiKey = "", voiceId = "v1")
        engine.stop()
        engine.shutdown()
    }

    @Test
    fun `speak before init drops chunk silently`() {
        val engine = ElevenLabsTtsEngine(apiKey = "", voiceId = "v1")
        // Should not throw — apiKey blank, no worker channel.
        engine.speak("hello", isLast = false)
        engine.speak("world", isLast = true)
    }

    @Test
    fun `setOnDone stores callback`() {
        val engine = ElevenLabsTtsEngine(apiKey = "", voiceId = "v1")
        var fired = 0
        engine.setOnDone { fired++ }
        // No way to fire it without a successful init + a real
        // AudioTrack, but we verify the assignment doesn't blow up.
        assertEquals(0, fired)
    }

    // -------------------- carry-byte streamPcm16 logic --------------------
    //
    // The PCM decoder must survive HTTP-chunked InputStreams that return
    // odd byte counts. The carry-byte logic in streamPcm16 is the most
    // non-obvious correctness piece; these tests pin it down.

    /** InputStream that returns successive [chunkSizes] worth of [src] per read(). */
    private class ChunkedStream(
        private val src: ByteArray,
        private val chunkSizes: IntArray,
    ) : InputStream() {
        private var pos = 0
        private var chunkIdx = 0

        override fun read(): Int {
            if (pos >= src.size) return -1
            return src[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= src.size) return -1
            val want = if (chunkIdx < chunkSizes.size) chunkSizes[chunkIdx++] else len
            val n = minOf(want, len, src.size - pos)
            System.arraycopy(src, pos, b, off, n)
            pos += n
            return n
        }
    }

    private fun shortsToBytes(shorts: ShortArray): ByteArray {
        val out = ByteArray(shorts.size * 2)
        for (i in shorts.indices) {
            out[i * 2] = (shorts[i].toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((shorts[i].toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun `streamPcm16 decodes aligned chunks correctly`() = runBlocking {
        val expected = shortArrayOf(0x0100, 0x0302, 0x0504, 0x0706, 0x0908, 0x0B0A)
        val bytes = shortsToBytes(expected)
        // Single read returns everything aligned.
        val stream = ChunkedStream(bytes, intArrayOf(bytes.size))
        val collected = mutableListOf<Short>()
        val total = ElevenLabsTtsEngine.streamPcm16(stream) { samples ->
            collected.addAll(samples.toList())
        }
        assertEquals(bytes.size.toLong(), total)
        assertArrayEquals(expected, collected.toShortArray())
    }

    @Test
    fun `streamPcm16 handles odd-byte read at chunk boundary`() = runBlocking {
        // 12 bytes = 6 samples. Returns 5 bytes, then 7 bytes — the
        // first read leaves an unpaired byte that MUST be carried.
        val expected = shortArrayOf(0x0100, 0x0302, 0x0504, 0x0706, 0x0908, 0x0B0A)
        val bytes = shortsToBytes(expected)
        val stream = ChunkedStream(bytes, intArrayOf(5, 7))
        val collected = mutableListOf<Short>()
        ElevenLabsTtsEngine.streamPcm16(stream) { samples ->
            collected.addAll(samples.toList())
        }
        assertArrayEquals(expected, collected.toShortArray())
    }

    @Test
    fun `streamPcm16 handles consecutive single-byte reads`() = runBlocking {
        // Pathological: every read returns 1 byte. Each iteration carries
        // the previous byte, then the carry combined with the new byte
        // forms one frame.
        val expected = shortArrayOf(0x0100, 0x0302, 0x0504)
        val bytes = shortsToBytes(expected)
        val stream = ChunkedStream(bytes, IntArray(bytes.size) { 1 })
        val collected = mutableListOf<Short>()
        ElevenLabsTtsEngine.streamPcm16(stream) { samples ->
            collected.addAll(samples.toList())
        }
        assertArrayEquals(expected, collected.toShortArray())
    }

    @Test
    fun `streamPcm16 drops orphaned trailing byte at end of stream`() = runBlocking {
        // 5-byte body — 2 frames + 1 orphan. The orphan is held in the
        // carry buffer and never makes it to a frame because the stream
        // closed before another byte arrived. That single byte is lost,
        // which is correct behavior for a truncated PCM stream.
        val bytes = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x55)
        val stream = ChunkedStream(bytes, intArrayOf(5))
        val collected = mutableListOf<Short>()
        ElevenLabsTtsEngine.streamPcm16(stream) { samples ->
            collected.addAll(samples.toList())
        }
        assertEquals(2, collected.size)
        assertEquals(0x0100.toShort(), collected[0])
        assertEquals(0x0302.toShort(), collected[1])
    }
}
