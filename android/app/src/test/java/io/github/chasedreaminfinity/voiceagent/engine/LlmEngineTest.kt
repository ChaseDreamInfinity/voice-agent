package io.github.chasedreaminfinity.voiceagent.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Covers the WAV-header construction that wraps raw PCM before it enters the
 * LiteRT-LM `Content.AudioBytes` codepath. miniaudio rejects raw PCM with
 * error -10; the header bytes are load-bearing.
 */
class LlmEngineTest {

    @Test
    fun `pcm16ToWav writes a valid 44-byte RIFF header followed by the PCM payload`() {
        // 4 samples of 16-bit LE PCM = 8 bytes
        val pcm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0001); putShort(0x0002); putShort(0x7FFF); putShort(0x8000.toShort())
        }.array()

        val wav = LlmEngine.pcm16ToWav(pcm, sampleRate = 16000, channels = 1)
        val view = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)

        // Total length: 44-byte header + 8-byte payload
        assertEquals(52, wav.size)

        // RIFF chunk descriptor
        assertEquals('R'.code.toByte(), wav[0])
        assertEquals('I'.code.toByte(), wav[1])
        assertEquals('F'.code.toByte(), wav[2])
        assertEquals('F'.code.toByte(), wav[3])
        assertEquals(36 + pcm.size, view.getInt(4))   // chunk size
        assertEquals('W'.code.toByte(), wav[8])
        assertEquals('A'.code.toByte(), wav[9])
        assertEquals('V'.code.toByte(), wav[10])
        assertEquals('E'.code.toByte(), wav[11])

        // fmt subchunk
        assertEquals('f'.code.toByte(), wav[12])
        assertEquals('m'.code.toByte(), wav[13])
        assertEquals('t'.code.toByte(), wav[14])
        assertEquals(' '.code.toByte(), wav[15])
        assertEquals(16, view.getInt(16))             // fmt chunk size
        assertEquals(1, view.getShort(20).toInt())    // audioFormat = PCM
        assertEquals(1, view.getShort(22).toInt())    // numChannels
        assertEquals(16000, view.getInt(24))          // sampleRate
        assertEquals(32000, view.getInt(28))          // byteRate = 16000 * 1 * 2
        assertEquals(2, view.getShort(32).toInt())    // blockAlign = 1 * 16/8
        assertEquals(16, view.getShort(34).toInt())   // bitsPerSample

        // data subchunk
        assertEquals('d'.code.toByte(), wav[36])
        assertEquals('a'.code.toByte(), wav[37])
        assertEquals('t'.code.toByte(), wav[38])
        assertEquals('a'.code.toByte(), wav[39])
        assertEquals(pcm.size, view.getInt(40))

        // Payload
        assertArrayEquals(pcm, wav.copyOfRange(44, 52))
    }

    @Test
    fun `pcm16ToWav scales byteRate and blockAlign with channel count`() {
        val wav = LlmEngine.pcm16ToWav(ByteArray(0), sampleRate = 16000, channels = 2)
        val view = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, view.getShort(22).toInt())
        assertEquals(64000, view.getInt(28))          // 16000 * 2 * 2
        assertEquals(4, view.getShort(32).toInt())    // 2 * 16/8
    }
}
