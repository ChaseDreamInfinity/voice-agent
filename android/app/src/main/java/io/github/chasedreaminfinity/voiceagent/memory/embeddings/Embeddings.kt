package io.github.chasedreaminfinity.voiceagent.memory.embeddings

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Embeddings live as `ByteArray` in Room (BLOB column) and as `FloatArray`
 * everywhere else. These helpers convert between the two with a single
 * `ByteBuffer` round-trip — no per-element copy loop.
 *
 * Layout: little-endian IEEE-754 floats, `4 * dim` bytes per vector. Stable
 * across architectures (we never read these bytes outside Android, but
 * being explicit costs nothing).
 */
internal fun FloatArray.toBlob(): ByteArray {
    val buf = ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN)
    buf.asFloatBuffer().put(this)
    return buf.array()
}

internal fun ByteArray.toFloatArray(): FloatArray {
    val floatBuf = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    val out = FloatArray(floatBuf.remaining())
    floatBuf.get(out)
    return out
}
